package dev.vexelray.knowledge.acceptance;

import dev.vexelray.knowledge.acceptance.model.Bought;
import dev.vexelray.knowledge.acceptance.model.Bought_;
import dev.vexelray.knowledge.acceptance.model.Customer;
import dev.vexelray.knowledge.acceptance.model.Customer_;
import dev.vexelray.knowledge.acceptance.model.ModelSchema;
import dev.vexelray.knowledge.acceptance.model.Product;
import dev.vexelray.knowledge.acceptance.model.ProductV1_;
import dev.vexelray.knowledge.acceptance.model.ProductV2_;
import dev.vexelray.knowledge.acceptance.model.Product_;
import dev.vexelray.knowledge.acceptance.model.Region;
import dev.vexelray.knowledge.acceptance.model.Region_;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.Query;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.testkit.LocalDriver;
import dev.vexelray.knowledge.vector.Scoring;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Random;

import static dev.vexelray.knowledge.acceptance.EntityWorkload.check;
import static dev.vexelray.knowledge.acceptance.EntityWorkload.commit;
import static dev.vexelray.knowledge.acceptance.EntityWorkload.expect;

/**
 * The vector half of the acceptance workload (slice 4 plan §1.2), in a directory of its own: two embedding versions
 * of products, {@code product@v1} ({@code float32}, cosine and L2 indexes) and {@code product@v2} ({@code int8}, a
 * dot index), written with their products. {@code product@v1} is made active and the default; nearest-neighbour
 * searches in each scoring mode, by the base name and by key, filtered, typed, and over a traversal of the market
 * graph, are checked against a reference that scores every stored vector exactly. Then a restart (the indexes loaded
 * from their files), re-embeds, deletes and inserts, the default switched to {@code product@v2}, and another restart.
 * Every HNSW answer must equal the reference: with at most 128 vectors the beam covers them all.
 *
 * <p>The kill test's writer adds a product with a vector to every batch; {@link #verifyKilled} finds each by its own
 * vector.
 */
final class VectorWorkload {

    static final int PRODUCTS = 100;
    static final int BOUGHT = 10;            // products per customer, none shared
    static final int CUSTOMERS = 3;
    static final int DIMS = 8;

    private VectorWorkload() {
    }

    /** Version 1's vector for seed {@code n}: Gaussian, so no two are parallel. */
    static Vec v1(long n) {
        Random r = new Random(n * 7919 + 1);
        float[] f = new float[DIMS];
        for (int i = 0; i < DIMS; i++) {
            f[i] = (float) r.nextGaussian();
        }
        return Vec.float32(f);
    }

    /** Version 2's vector for seed {@code n}: {@code int8}, never all zero. */
    static Vec v2(long n) {
        Random r = new Random(n * 104_729 + 3);
        byte[] b = new byte[DIMS];
        for (int i = 0; i < DIMS; i++) {
            b[i] = (byte) (r.nextInt(201) - 100);
        }
        b[0] = b[0] == 0 ? 1 : b[0];
        return Vec.int8(0.05f, b);
    }

    static String text(Vec v) {
        return "(vec " + v.type().name().toLowerCase(java.util.Locale.ROOT) + " " + v.dims() + " \""
                + Base64.getEncoder().encodeToString(v.encoded()) + "\")";
    }

    static void product(Txn t, int i, long seed) {
        Ref<Product> p = t.newRef(Product_.TYPE);
        t.put(new Product(p, "v-" + i, new BigDecimal(i + ".25")));
        t.embed(ProductV1_.SPACE, p, v1(seed), null);
        t.embed(ProductV2_.SPACE, p, v2(seed), null);
    }

    static Ref<Product> bySku(Txn t, String sku) {
        return t.query(Query.from(Product_.TYPE).where(Product_.sku.eq(sku))).list().getFirst().id();
    }

    /** Products 0 to 99 with both versions; three customers, each having bought ten of them. */
    static void populate(ShardEngine e) {
        check(e.register(ModelSchema.INSTANCE));
        commit(e, t -> {
            for (int i = 0; i < PRODUCTS; i++) {
                product(t, i, i);
            }
        });
        commit(e, t -> {
            Ref<Region> region = t.newRef(Region_.TYPE);
            t.put(new Region(region, "vectors"));
            for (int c = 0; c < CUSTOMERS; c++) {
                Ref<Customer> customer = t.newRef(Customer_.TYPE);
                t.put(new Customer(customer, region, "buyer-" + c, null));
                for (int k = 0; k < BOUGHT; k++) {
                    t.put(new Bought(t.newRef(Bought_.TYPE), customer, bySku(t, "v-" + (c * BOUGHT + k)), 1));
                }
            }
        });
        check(e.ddl(Ddl.setEmbeddingState("product@v1", EmbeddingState.ACTIVE)));
        check(e.ddl(Ddl.setEmbeddingState("product@v1", EmbeddingState.DEFAULT)));
    }

    /**
     * Re-embeds products 0 to 19 in both versions, deletes 90 to 99, inserts 100 to 109; then makes {@code product@v2}
     * active and the default, demoting {@code product@v1}.
     */
    static void change(ShardEngine e) {
        commit(e, t -> {
            for (int i = 0; i < 20; i++) {
                Ref<Product> p = bySku(t, "v-" + i);
                t.embed(ProductV1_.SPACE, p, v1(1000 + i), null);
                t.embed(ProductV2_.SPACE, p, v2(1000 + i), null);
            }
        });
        commit(e, t -> {
            for (int i = 90; i < PRODUCTS; i++) {
                t.delete(bySku(t, "v-" + i));
            }
            for (int i = PRODUCTS; i < PRODUCTS + 10; i++) {
                product(t, i, i);
            }
        });
        check(e.ddl(Ddl.setEmbeddingState("product@v2", EmbeddingState.ACTIVE)));
        check(e.ddl(Ddl.setEmbeddingState("product@v2", EmbeddingState.DEFAULT)));
    }

    /** The seed each product's vectors were written from, by SKU number: after {@link #change}, or before. */
    static long seed(int i, boolean changed) {
        return changed && i < 20 ? 1000 + i : i;
    }

    /** The reference: every product in {@code ids}, scored exactly against its stored vector, best first, ties by ID. */
    static List<Id> reference(Txn t, List<Id> ids, String key, ScoreMode mode, Vec q, int k) {
        record Scored(Id id, float score) {
        }
        List<Scored> all = new ArrayList<>();
        for (Id id : ids) {
            t.vector("product", id, key).ifPresent(v -> {
                float s = Scoring.score(mode, v.vec(), q);
                if (!Float.isNaN(s)) {
                    all.add(new Scored(id, s));
                }
            });
        }
        all.sort((a, b) -> a.score() != b.score() ? (Scoring.better(mode, a.score(), b.score()) ? -1 : 1)
                : a.id().compareTo(b.id()));
        return all.stream().limit(k).map(Scored::id).toList();
    }

    static List<Id> ids(QueryResult r, String column) {
        int at = r.columns().indexOf(column);
        return r.rows().stream().map(row -> (Id) row.get(at)).toList();
    }

    /** Runs {@code ir} and checks its plan names {@code path} and its answer is {@code want}. */
    static void search(Txn t, String ir, String path, List<Id> want, String what) {
        String plan = t.explain(IrText.parseRel(ir)).toString();
        if (!plan.contains(path)) {
            throw new IllegalStateException(what + ": not by " + path + ":\n" + plan);
        }
        QueryResult got = t.query(IrText.parseRel(ir));
        expect(want, ids(got, "p.id"), what + " (" + got.audit().vectors() + ")");
    }

    /** Waits until a search by the default's index is answered by it, not by the fallback, after an open. */
    static void awaitIndexes(ShardEngine e, String key) {
        long deadline = System.nanoTime() + 60_000_000_000L;
        String ir = "(nearest (scan product p) p " + key + " dot " + text(key.equals("product@v1") ? v1(0) : v2(0))
                + " 3 s)";
        while (true) {
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                String audit = t.query(IrText.parseRel(ir)).audit().vectors().toString();
                if (!audit.contains("fell back")) {
                    return;
                }
                if (System.nanoTime() > deadline) {
                    throw new IllegalStateException("the indexes were not ready: " + audit);
                }
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(ie);
            }
        }
    }

    /** Every check, with {@code product@v1} the default or, once {@code changed}, {@code product@v2}. */
    static void verify(ShardEngine e, boolean changed) {
        check(e.register(ModelSchema.INSTANCE));
        String def = changed ? "product@v2" : "product@v1";
        String other = changed ? "product@v1" : "product@v2";
        awaitIndexes(e, def);
        awaitIndexes(e, other);
        expect(changed ? EmbeddingState.DEFAULT : EmbeddingState.BUILDING,
                e.embedding("product@v2").orElseThrow().state(), "product@v2's state");
        expect(changed ? EmbeddingState.ACTIVE : EmbeddingState.DEFAULT,
                e.embedding("product@v1").orElseThrow().state(), "product@v1's state");
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            List<Product> products = t.query(Query.from(Product_.TYPE).where(Product_.sku.startsWith("v-"))).list();
            List<Id> all = products.stream().map(p -> p.id().id()).toList();
            expect(changed ? PRODUCTS : PRODUCTS, all.size(), "products");
            // The rows hold what was written.
            for (Product p : products) {
                int i = Integer.parseInt(p.sku().substring(2));
                expect(v1(seed(i, changed)), t.vector(ProductV1_.SPACE, p.id()).orElseThrow().vec(), p.sku() + " v1");
                expect(v2(seed(i, changed)), t.vector(ProductV2_.SPACE, p.id()).orElseThrow().vec(), p.sku() + " v2");
            }
            for (int n = 0; n < 3; n++) {
                Vec q1 = v1(5000 + n);
                Vec q2 = v2(5000 + n);
                for (ScoreMode mode : ScoreMode.values()) {
                    // By the base name: the default, by its index (another metric's with over-fetch).
                    Vec q = changed ? q2 : q1;
                    search(t, "(nearest (scan product p) p product " + mode.text() + " " + text(q) + " 10 s)",
                            " hnsw ", reference(t, all, def, mode, q, 10), "product " + mode.text());
                    // By key, the other version.
                    Vec o = changed ? q1 : q2;
                    search(t, "(nearest (scan product p) p " + other + " " + mode.text() + " " + text(o) + " 5 s)",
                            " hnsw ", reference(t, all, other, mode, o, 5), other + " " + mode.text());
                    // Filtered: the filter applied in the graph's walk, k still found.
                    List<Id> some = products.stream().filter(p -> !p.sku().startsWith("v-3")).map(p -> p.id().id())
                            .toList();
                    search(t, "(nearest (filter (scan product p) (not (starts-with p.sku \"v-3\"))) p " + def + " "
                                    + mode.text() + " " + text(q) + " 7 s)",
                            " hnsw ", reference(t, some, def, mode, q, 7), "filtered " + mode.text());
                }
                // A traversal ranked by similarity: what the buyers bought, nearest first.
                List<Id> bought = new ArrayList<>();
                for (Product p : products) {
                    if (Integer.parseInt(p.sku().substring(2)) < CUSTOMERS * BOUGHT) {
                        bought.add(p.id().id());
                    }
                }
                search(t, "(nearest (expand (scan customer c) c market (bought) out - p inner) p product@v1 cosine "
                        + text(q1) + " 4 s)", "flat", reference(t, bought, "product@v1", ScoreMode.COSINE, q1, 4),
                        "a traversal ranked");
                // Typed.
                List<Id> typed = t.query(Query.from(Product_.TYPE).nearest(ProductV1_.SPACE, q1, ScoreMode.L2, 6))
                        .list().stream().map(p -> p.id().id()).toList();
                expect(reference(t, all, "product@v1", ScoreMode.L2, q1, 6), typed, "typed nearest");
            }
        }
    }

    /** The whole vector run: populate, verify, restart, verify, change, verify, restart, verify. */
    static void run(Path dir) throws IOException {
        try (ShardEngine e = ShardEngine.open(dir, Workload.SETTINGS, new LocalDriver())) {
            populate(e);
            verify(e, false);
        }
        try (ShardEngine e = ShardEngine.open(dir, Workload.SETTINGS, new LocalDriver())) {
            verify(e, false);
            change(e);
            verify(e, true);
        }
        try (ShardEngine e = ShardEngine.open(dir, Workload.SETTINGS, new LocalDriver())) {
            verify(e, true);
        }
    }

    // ---- the kill test's vectors ----

    /** In a killed writer's batch: product {@code w-<seq>}, with its version 1 vector. */
    static void product(Txn t, long seq) {
        Ref<Product> p = t.newRef(Product_.TYPE);
        t.put(new Product(p, "w-" + seq, BigDecimal.ONE));
        t.embed(ProductV1_.SPACE, p, v1(seq), null);
    }

    /** What a killed writer left: one product per whole batch, each found first by its own vector, in the graph. */
    static void verifyKilled(ShardEngine e, long batches) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            List<Product> written = t.query(Query.from(Product_.TYPE).where(Product_.sku.startsWith("w-"))).list();
            expect(batches, (long) written.size(), "the writer's products");
            List<Id> all = written.stream().map(p -> p.id().id()).toList();
            for (Product p : written) {
                long seq = Long.parseLong(p.sku().substring(2));
                expect(v1(seq), t.vector(ProductV1_.SPACE, p.id()).orElseThrow().vec(), p.sku() + "'s vector");
            }
            for (long b = 0; b < batches; b += Math.max(1, batches / 7)) {
                Vec q = v1(b * Workload.BATCH);
                search(t, "(nearest (scan product p) p product@v1 cosine " + text(q) + " 3 s)", " hnsw ",
                        reference(t, all, "product@v1", ScoreMode.COSINE, q, 3), "the writer's product " + b);
            }
        }
    }
}
