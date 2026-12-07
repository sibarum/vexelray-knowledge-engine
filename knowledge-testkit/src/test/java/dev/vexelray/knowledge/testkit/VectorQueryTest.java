package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.Query;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.QueryTooLarge;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.DocV2_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import dev.vexelray.knowledge.testkit.kb.Kb_;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 4 plan §7.7 and §8.1, flat vector search: a nearest ranks best first in each mode, ties by entity ID, and
 * leaves out entities with no vector or no score; each path gives the same rows, and EXPLAIN and the audit name it;
 * similarity works in filters, sorts and projections; a base name resolves to the default at the snapshot; the
 * analyser refuses what does not fit; the typed API builds the same.
 */
final class VectorQueryTest {

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine e;
    Ref<Doc> d0;
    Ref<Doc> d1;
    final List<Ref<Chunk>> c = new ArrayList<>();          // c.get(1) is c1, and so on; c.get(0) is unused

    static final Vec Q = Vec.float32(1, 0, 0, 0);
    static final String QV = "(vec float32 4 \"AACAPwAAAAAAAAAAAAAAAA==\")";

    @BeforeEach
    void setUp() throws IOException {
        driver = new LocalDriver();
        e = Hosts.open(io, EngineTest.SETTINGS, driver);
        assertTrue(e.register(KbSchema.INSTANCE).committed());
        c.add(null);
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            d0 = t.newRef(Doc_.TYPE);
            d1 = t.newRef(Doc_.TYPE);
            t.put(new Doc(d0, "Rudders", "sea"));
            t.put(new Doc(d1, "Sails", null));
            float[][] vecs = {{1, 0, 0, 0}, {2, 0, 0, 0}, {0, 1, 0, 0}, {0, 0, 0, 0}, {-1, 0, 0, 0}, {1, 1, 0, 0}};
            for (int i = 0; i < vecs.length; i++) {
                Ref<Chunk> ref = t.newRef(Chunk_.TYPE);
                c.add(ref);
                t.put(new Chunk(ref, i < 5 ? d0 : d1, "chunk " + (i + 1), i + 1));
                t.embed(DocV1_.SPACE, ref, Vec.float32(vecs[i]), null);
            }
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        for (int i = 2; i < c.size(); i++) {
            assertTrue(c.get(i - 1).id().compareTo(c.get(i).id()) < 0, "IDs come in order");
        }
    }

    @AfterEach
    void tearDown() {
        e.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    QueryResult query(String ir) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.query(IrText.parseRel(ir));
        }
    }

    QueryResult query(String ir, int choice) {
        try (Txn t = Hosts.inProcess(e).begin(TxnOptions.snapshot(), cs -> choice)) {
            return t.query(IrText.parseRel(ir));
        }
    }

    String explain(String ir, int choice) {
        try (Txn t = Hosts.inProcess(e).begin(TxnOptions.snapshot(), cs -> choice)) {
            return t.explain(IrText.parseRel(ir)).toString();
        }
    }

    /** The chunks a result holds, as their numbers: c3 is 3. */
    List<Integer> chunks(QueryResult r) {
        List<Integer> out = new ArrayList<>();
        int column = r.columns().indexOf("c.id");
        for (int i = 0; i < r.rows().size(); i++) {
            Id id = column < 0 ? r.ids().get(i) : (Id) r.rows().get(i).get(column);
            out.add(c.indexOf(Ref.of(id)));
        }
        return out;
    }

    static String nearest(String input, String mode, int k, String scoreAs) {
        return "(nearest " + input + " c doc@v1 " + mode + " " + QV + " " + k + " " + scoreAs + ")";
    }

    @Test
    void eachModeRanksBestFirstTiesByIdAndLeavesOutWhatHasNoScore() {
        // c4 is a zero vector: no cosine or l2_unit score. c1 and c2 point the same way; c6 is at 45 degrees.
        assertEquals(List.of(1, 2, 6, 3, 5), chunks(query(nearest("(scan chunk c)", "cosine", 10, "-"))));
        assertEquals(List.of(2, 1, 6, 3, 4, 5), chunks(query(nearest("(scan chunk c)", "dot", 10, "-"))));
        assertEquals(List.of(1, 2, 4, 6, 3, 5), chunks(query(nearest("(scan chunk c)", "l2", 10, "-"))));
        assertEquals(List.of(1, 2, 6, 3, 5), chunks(query(nearest("(scan chunk c)", "l2_unit", 10, "-"))));
        assertEquals(List.of(2, 1), chunks(query(nearest("(scan chunk c)", "dot", 2, "-"))), "k");
        // The score, bound: a float8 holding the float32.
        QueryResult r = query(nearest("(scan chunk c)", "l2", 3, "s"));
        assertEquals(List.of("c.id", "c.doc", "c.text", "c.seq", "s.score"), r.columns());
        List<Object> scores = r.rows().stream().map(x -> x.get(4)).toList();
        assertEquals(List.of(0.0, 1.0, 1.0), scores);
        // A filter before: k after it. After: on the k.
        assertEquals(List.of(2, 6, 3), chunks(query(nearest("(filter (scan chunk c) (> c.seq 1))", "cosine", 3, "-"))));
        assertEquals(List.of(2), chunks(query("(filter " + nearest("(scan chunk c)", "cosine", 3, "-")
                + " (= c.seq 2))")));
        // A chunk without a vector in the space is left out: doc@v2 has none yet but c3's.
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.embed(DocV2_.SPACE, c.get(3), Vec.int8(1, new byte[] {1, 0, 0, 0, 0, 0, 0, 0}), null);
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        assertEquals(List.of(3), chunks(query("(nearest (scan chunk c) c doc@v2 dot (vec int8 8 \""
                + java.util.Base64.getEncoder().encodeToString(Vec.int8(1, new byte[8]).encoded()) + "\") 5 -)")));
    }

    @Test
    void everyPathGivesTheSameRowsAndExplainAndTheAuditNameIt() {
        String scan = nearest("(scan chunk c)", "cosine", 3, "s");
        assertEquals("""
                nearest c doc@v1 cosine k 3 by flat input as s  [cost 2000]
                  access chunk as c by table scan  [cost 1000]
                """, explain(scan, 0));
        assertEquals("""
                nearest c doc@v1 cosine k 3 by flat space $vec:doc@v1:chunk as s  [cost 2000]
                  access chunk as c by table scan  [cost 1000]
                """, explain(scan, 1));
        QueryResult byInput = query(scan, 0);
        QueryResult bySpace = query(scan, 1);
        assertEquals(byInput.rows(), bySpace.rows());
        assertEquals(List.of("doc@v1 cosine flat input: 6 scored"), byInput.audit().vectors());
        assertEquals(List.of("doc@v1 cosine flat space $vec:doc@v1:chunk: 6 scored"), bySpace.audit().vectors());

        String filtered = nearest("(filter (scan chunk c) (>= c.seq 3))", "dot", 10, "-");
        assertEquals(chunks(query(filtered, 0)), chunks(query(filtered, 1)));
        assertEquals(List.of(6, 3, 4, 5), chunks(query(filtered, 1)));
        assertEquals("doc@v1 dot flat space $vec:doc@v1:chunk: 4 scored", query(filtered, 1).audit().vectors()
                .getFirst(), "the filter is applied before scoring");

        // Under a document: one path, the subtree's rows.
        String under = nearest("(under chunk c (id \"" + d1.id() + "\"))", "dot", 10, "-");
        assertEquals("""
                nearest c doc@v1 dot k 10 by flat input  [cost 200]
                  access chunk as c by under %s  [cost 100]
                """.formatted(d1.id()), explain(under, 1));
        assertEquals(List.of(6), chunks(query(under, 1)));

        // Over a traversal: the chunks of the documents titled Rudders, ranked.
        String hop = "(nearest (expand (filter (scan doc d) (= d.title \"Rudders\")) d kb (of) in - c inner) c doc@v1 "
                + "l2 " + QV + " 2 -)";
        assertTrue(explain(hop, 0).startsWith("nearest c doc@v1 l2 k 2 by flat input"), explain(hop, 0));
        assertEquals(List.of(1, 2), chunks(query(hop)));
    }

    @Test
    void similarityScoresInFiltersSortsAndProjections() {
        String sim = "(similarity cosine doc@v1 c " + QV + ")";
        assertEquals(List.of(1, 2, 6), chunks(query("(filter (scan chunk c) (> " + sim + " (float8 0.5)))")));
        assertEquals(List.of(4), chunks(query("(filter (scan chunk c) (is-null " + sim + "))")), "a zero vector");
        // Sorted: nulls first ascending, as the value order has it; ties keep their scan order.
        assertEquals(List.of(4, 5, 3, 6, 1, 2), chunks(query("(sort (scan chunk c) (asc " + sim + "))")));
        QueryResult p = query("(project (filter (scan chunk c) (= c.seq 1)) p (s " + sim + ") (d (similarity dot doc@v1 c "
                + QV + ")))");
        assertEquals(List.of(Row.of(1.0, 1.0)), p.rows());
        // A check cannot name one: it has no spaces.
        String v = assertThrows(EngineException.class, () -> e.ddl(Ddl.addCheck("chunk", new CheckDef("near",
                "(> (similarity cosine doc@v1 chunk " + QV + ") 0)")))).getMessage();
        assertTrue(v.contains("needs embedding spaces"), v);
    }

    @Test
    void theAnalyserRefusesWhatDoesNotFit() {
        record Case(String ir, String problem) {
        }
        for (Case k : List.of(
                new Case("(nearest (scan chunk c) c doc@v9 cosine " + QV + " 3 -)", "no embedding doc@v9"),
                new Case("(nearest (scan chunk c) c doc cosine " + QV + " 3 -)", "embedding doc has no default version"),
                new Case("(nearest (scan chunk c) c doc@v1 cosine (vec float32 2 \"AACAPwAAAAA=\") 3 -)",
                        "holds FLOAT32[4] vectors; the query vector is FLOAT32[2]"),
                new Case("(nearest (scan chunk c) c doc@v1 cosine (vec float16 4 \"ADwAAAAAAAA=\") 3 -)",
                        "the query vector is FLOAT16[4]"),
                new Case("(nearest (scan doc c) c doc@v1 cosine " + QV + " 3 -)", "does not apply to doc"),
                new Case("(nearest (scan chunk c) x doc@v1 cosine " + QV + " 3 -)", "a nearest of x"),
                new Case("(nearest (project (scan chunk c) p (n c.seq)) p doc@v1 cosine " + QV + " 3 -)",
                        "which is not an entity source"),
                new Case("(nearest (scan chunk c) c doc@v1 cosine " + QV + " 3 c2)", null),
                new Case("(filter (scan chunk c) (> (similarity cosine doc@v1 x " + QV + ") 0))", "a similarity of x"),
                new Case("(filter (scan chunk c) (> (similarity cosine doc@v1 c " + QV + ") 1))", null),
                new Case("(filter (scan chunk c) (similarity cosine doc@v1 c " + QV + "))", "expected BOOL"))) {
            if (k.problem() == null) {
                query(k.ir());                                          // these analyse
                continue;
            }
            String v = assertThrows(EngineException.class, () -> query(k.ir()), k.ir()).getMessage();
            assertTrue(v.contains(k.problem()), v + " / " + k.problem());
        }
        // A retired version is refused; a building one may be named by its key.
        query("(nearest (scan chunk c) c doc@v2 dot (vec int8 8 \"AACAPwAAAAAAAAAA\") 3 -)");
        assertTrue(e.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.RETIRED)).committed());
        String v = assertThrows(EngineException.class, () -> query("(nearest (scan chunk c) c doc@v2 dot "
                + "(vec int8 8 \"AACAPwAAAAAAAAAA\") 3 -)")).getMessage();
        assertTrue(v.contains("doc@v2 is retired"), v);
        // k is held, so it is bounded by query.maxRows.
        assertThrows(QueryTooLarge.class, () -> query(nearest("(scan chunk c)", "dot", 2_000_000, "-")));
    }

    @Test
    void aBaseNameMeansTheDefaultAtTheSnapshot() {
        String byBase = "(nearest (scan chunk c) c doc cosine " + QV + " 1 -)";
        assertTrue(e.ddl(Ddl.setEmbeddingState("doc@v1", EmbeddingState.DEFAULT)).committed());
        assertEquals(List.of(1), chunks(query(byBase)));
        assertTrue(query(byBase).audit().vectors().getFirst().startsWith("doc@v1 "), "the audit names the version");
    }

    @Test
    void theTypedApiBuildsTheSame() {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Query<Chunk> top = Query.from(Chunk_.TYPE).where(Chunk_.seq.gt(1))
                    .nearest(DocV1_.SPACE, Q, ScoreMode.COSINE, 3);
            assertEquals(new Rel.Nearest(new Rel.Filter(new Rel.Scan("chunk", "chunk"), Chunk_.seq.gt(1).expr()),
                    "chunk", "doc@v1", ScoreMode.COSINE, Q, 3, null), top.toRel());
            assertEquals(List.of(c.get(2), c.get(6), c.get(3)), t.query(top).list().stream().map(Chunk::id).toList());
            // A predicate after the nearest applies to its k.
            assertEquals(List.of(c.get(6)), t.query(top.where(Chunk_.seq.eq(6))).list().stream().map(Chunk::id)
                    .toList());
            // Similarity in a sort, steered by a traversal: the chunks of d0, best first.
            Query<Chunk> steered = Query.from(Doc_.TYPE).where(Doc_.title.eq("Rudders")).hopIn(Kb_.of)
                    .where(DocV1_.SPACE.similarity(ScoreMode.L2, Q).lt(1.5))
                    .orderBy(DocV1_.SPACE.similarity(ScoreMode.L2, Q).asc()).limit(3);
            assertEquals(List.of(c.get(1), c.get(2), c.get(4)), t.query(steered).list().stream().map(Chunk::id)
                    .toList());
            assertThrows(IllegalStateException.class, () -> top.nearest(DocV1_.SPACE, Q, ScoreMode.DOT, 1));
            assertThrows(IllegalStateException.class, () -> top.distinct());
        }
        // The similarity names the stage's binding when it is not the last.
        Expr.Similarity s = DocV1_.SPACE.similarity(ScoreMode.DOT, Q).expr();
        assertEquals("chunk", s.source());
    }
}
