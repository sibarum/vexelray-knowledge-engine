package dev.vexelray.knowledge.workload;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.vector.CoverageInfo;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.client.Embedder;
import dev.vexelray.knowledge.expr.IrText;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static dev.vexelray.knowledge.workload.ClaimPart.ok;

/**
 * Changing the model of a populated table from an application's own processes (slice 6 plan §1 items 8 to 10): phase 1
 * makes the pages with their vectors in {@code page@v1} and declares {@code page@v2}, which is asynchronous; {@code
 * fill} is an embedder, with a deterministic model, that fills it and may be killed and run again; phase 2 makes it the
 * default and drops the first; phase 3 finds it so after a restart, and embeds an edit.
 */
final class EmbedPart {

    static final TableDef PAGE = TableDef.builder("page").column("text", ColumnType.TEXT).notNull().build();
    static final int PAGES = 300;
    private static final int BATCH = 16;
    private static final int K = 10;

    private EmbedPart() {
    }

    static String phase(Engine e, String phase) {
        return switch (phase) {
            case "1" -> populate(e);
            case "fill" -> fill(e);
            case "2" -> change(e);
            case "3" -> after(e);
            default -> throw new IllegalArgumentException("the embed part has no phase " + phase);
        };
    }

    private static EmbeddingDef version(String key, int dims, boolean synchronous) {
        return new EmbeddingDef(key, List.of("page"), List.of("text"), ElementType.FLOAT32, dims, synchronous, List.of(),
                null, EmbeddingState.BUILDING);
    }

    /** The model of {@code dims} dimensions: the same vector for the same text, always. */
    private static Vec model(int dims, String text) {
        float[] v = new float[dims];
        for (int i = 0; i < dims; i++) {
            v[i] = 1 + Math.floorMod(text.hashCode() * (i + 7), 97);
        }
        return Vec.float32(v);
    }

    private static String populate(Engine e) {
        ok(e.ddl(Ddl.createTable(PAGE)));
        ok(e.ddl(Ddl.createEmbedding(version("page@v1", 2, true))));
        ok(e.ddl(Ddl.setEmbeddingState("page@v1", EmbeddingState.ACTIVE)));
        ok(e.ddl(Ddl.setEmbeddingState("page@v1", EmbeddingState.DEFAULT)));
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            for (int i = 0; i < PAGES; i++) {
                t.embed("page", t.insert("page", Row.of("page " + i)), "page@v1", model(2, "page " + i), null);
            }
            ok(t.commit(CommitOptions.none()));
        }
        ok(e.ddl(Ddl.createEmbedding(version("page@v2", 3, false))));
        if (e.ddl(Ddl.setEmbeddingState("page@v2", EmbeddingState.ACTIVE)).committed()) {
            throw new IllegalStateException("page@v2 is active with no vectors");
        }
        search(e, "page@v1 ", 2);
        return Integer.toString(PAGES);
    }

    /**
     * An embedder that ends when no page lacks its vector, printing {@code landed <n>} as it goes. Answers whether its
     * role may change the text it embeds: {@code denied} or {@code allowed}.
     */
    private static String fill(Engine e) {
        try (Embedder m = Embedder.of(e, () -> version("page@v2", 3, false), texts -> {
            pause(10);                                      // a model takes its time, and one can be killed in it
            return texts.stream().map(t -> model(3, t)).toList();
        }).batch(BATCH)) {
            while (true) {
                if (m.step()) {
                    System.out.println("landed " + m.landed());
                    System.out.flush();
                    continue;
                }
                CoverageInfo c = e.coverage("page@v2");
                if (m.inFlight() == 0 && !c.scanning() && c.pending() == 0) {
                    break;
                }
                pause(1);
            }
            if (m.failed() != 0) {
                throw new IllegalStateException(m.failed() + " vectors failed");
            }
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.update("page", pages(e).getFirst(), Row.of("not an embedder's to change"));
            t.snapshot();                                   // over a link a refusal may be met by the next call
            return "allowed";
        } catch (AccessDenied x) {
            return "denied";
        }
    }

    private static String change(Engine e) {
        covered(e);
        ok(e.ddl(Ddl.setEmbeddingState("page@v2", EmbeddingState.ACTIVE)));
        search(e, "page@v1 ", 2);
        ok(e.ddl(Ddl.setEmbeddingState("page@v2", EmbeddingState.DEFAULT)));
        search(e, "page@v2 ", 3);
        ok(e.ddl(Ddl.setEmbeddingState("page@v1", EmbeddingState.RETIRED)));
        ok(e.ddl(Ddl.dropEmbedding("page@v1")));
        search(e, "page@v2 ", 3);
        return Integer.toString(PAGES);
    }

    private static String after(Engine e) {
        covered(e);                                         // the restarted engine has read the table through
        search(e, "page@v2 ", 3);
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.update("page", pages(e).getFirst(), Row.of("edited"));
            ok(t.commit(CommitOptions.none()));
        }
        fill(e);
        covered(e);
        return Integer.toString(PAGES);
    }

    /** Waits for page@v2 to cover every commit so far, and checks each page's vector against its text. */
    private static void covered(Engine e) {
        int n = 0;
        try (Txn t = e.begin(TxnOptions.snapshot().covering("page@v2")); RowCursor c = t.scan("page")) {
            while (c.next()) {
                Embedded v = t.vector("page", c.id(), "page@v2").orElseThrow();
                if (v.stale() || !v.vec().equals(model(3, (String) c.row().get(0)))) {
                    throw new IllegalStateException(c.row() + " has " + v);
                }
                n++;
            }
        }
        if (n != PAGES) {
            throw new IllegalStateException(n + " pages, not " + PAGES);
        }
    }

    /** A search of {@code page}, which must be answered by {@code version}. */
    private static void search(Engine e, String version, int dims) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            var r = t.query(IrText.parseRel("(nearest (scan page c) c page cosine (vec float32 " + dims + " \""
                    + Base64.getEncoder().encodeToString(model(dims, "a query").encoded()) + "\") " + K + " -)"));
            String line = r.audit().vectors().getFirst();
            if (!line.startsWith(version) || r.rows().size() != K) {
                throw new IllegalStateException("not " + K + " by " + version + ": " + r.rows().size() + ", " + line);
            }
        }
    }

    private static List<Id> pages(Engine e) {
        List<Id> out = new ArrayList<>();
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("page")) {
            while (c.next()) {
                out.add(c.id());
            }
        }
        return out;
    }

    private static void pause(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException x) {
            throw new IllegalStateException(x);
        }
    }
}
