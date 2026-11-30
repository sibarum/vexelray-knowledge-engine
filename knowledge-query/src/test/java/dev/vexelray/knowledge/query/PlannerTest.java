package dev.vexelray.knowledge.query;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.index.BTreeIndex;
import dev.vexelray.knowledge.index.SecondaryIndex;
import dev.vexelray.knowledge.txn.Catalog;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.1: the planner's choices on fixed catalogs, as golden {@code EXPLAIN} output, and the analyser's
 * refusals.
 */
final class PlannerTest {

    static final TableDef TEAM = TableDef.builder("team").column("name", ColumnType.TEXT).notNull().build();
    static final TableDef PERSON = TableDef.builder("person")
            .column("name", ColumnType.TEXT).notNull()
            .column("email", ColumnType.TEXT)
            .column("age", ColumnType.INT4)
            .column("team", ColumnType.ID).references("team", DeleteRule.SET_NULL)
            .column("doc", ColumnType.JSON)
            .uniqueIndex("person_email", "email")
            .index("person_age_name", "age", "name")
            .index("person_name", "name")
            .build();
    static final TableDef ORDER = TableDef.builder("order_")
            .column("team", ColumnType.ID).notNull().references("team", DeleteRule.CASCADE).parent()
            .column("total", ColumnType.INT8)
            .build();
    static final TableDef FLAG = TableDef.builder("flag").column("why", ColumnType.TEXT).extensionOf("person").build();

    static final Catalog.Schema SCHEMA;

    static {
        Map<String, Catalog.Table> byName = new HashMap<>();
        Map<Integer, Catalog.Table> byId = new HashMap<>();
        int next = 16;
        for (TableDef d : List.of(TEAM, PERSON, ORDER, FLAG)) {
            List<Integer> ids = new ArrayList<>();
            for (int i = 0; i < d.allIndexes().size(); i++) {
                ids.add(next + 1 + i);
            }
            Catalog.Table t = new Catalog.Table(next, d, ids, d.hierarchical() ? next + 1 + ids.size() : 0,
                    List.of());
            byName.put(d.name(), t);
            byId.put(t.id(), t);
            next += 10;
        }
        SCHEMA = new Catalog.Schema(Map.copyOf(byName), Map.copyOf(byId));
    }

    static List<SecondaryIndex> indexes(Catalog.Table t) {
        List<SecondaryIndex> out = new ArrayList<>();
        for (int i = 0; i < t.def().allIndexes().size(); i++) {
            out.add(BTreeIndex.PLUGIN.create(t.indexIds().get(i), t.def().allIndexes().get(i), t.def(),
                    () -> Timestamp.ZERO));
        }
        return out;
    }

    static String explain(String rel) {
        return Planner.explain(plan(rel)).toString().strip();
    }

    static Physical plan(String rel) {
        return Planner.plan(IrText.parseRel(rel), SCHEMA, PlannerTest::indexes, Planner.Chooser.CHEAPEST);
    }

    static final Id TEAM_ID = Id.of(1000, 16, 1, 1);

    @Test
    void eachScanGetsItsCheapestPath() {
        assertEquals("access person as p by table scan  [cost 1000]", explain("(scan person p)"));
        assertEquals("access person as p by index person_email = (\"a@x\") where (= p.email \"a@x\")  [cost 1]",
                explain("(filter (scan person p) (= p.email \"a@x\"))"), "a unique equality");
        assertEquals("access person as p by index person_age_name = (30 \"ada\") where (and (= p.age 30) "
                        + "(= p.name \"ada\"))  [cost 10]",
                explain("(filter (scan person p) (and (= p.age 30) (= p.name \"ada\")))"), "an equality on two columns");
        assertEquals("access person as p by index person_age_name [(18), (65)) where (and (>= p.age 18) "
                        + "(< p.age 65))  [cost 50]",
                explain("(filter (scan person p) (and (>= p.age 18) (< p.age 65)))"), "a range");
        assertEquals("access person as p by index person_age_name ((18), +inf) where (< 18 p.age)  [cost 200]",
                explain("(filter (scan person p) (< 18 p.age))"), "the constant on the left, flipped");
        assertEquals("access person as p by index person_name prefix \"A\" where (starts-with p.name \"A\")  [cost 20]",
                explain("(filter (scan person p) (starts-with p.name \"A\"))"));
        assertEquals("access person as p by id " + TEAM_ID + " where (= p.id (id \"" + TEAM_ID + "\"))  [cost 1]",
                explain("(filter (scan person p) (= p.id (id \"" + TEAM_ID + "\")))"), "the entity ID");
        assertEquals("access person as p by index person__team = ((id \"" + TEAM_ID + "\")) where (= p.team (id \""
                        + TEAM_ID + "\"))  [cost 10]",
                explain("(filter (scan person p) (= p.team (id \"" + TEAM_ID + "\")))"), "a reverse index");
        assertEquals("access person as p by table scan where (or (= p.age 1) (= p.age 2))  [cost 1000]",
                explain("(filter (scan person p) (or (= p.age 1) (= p.age 2)))"), "a disjunction uses no index");
        assertEquals("access person as p by table scan where (= p.age (int8 30))  [cost 1000]",
                explain("(filter (scan person p) (= p.age (int8 30)))"), "a constant of another type uses none");
        assertEquals("access person as p by table scan where (= p.email (null text))  [cost 1000]",
                explain("(filter (scan person p) (= p.email (null text)))"), "null matches nothing");
    }

    @Test
    void filtersSortsAndLimitsStackAsPlanned() {
        assertEquals("""
                        limit 10 offset 5
                          top-k 15 (asc p.name) (desc p.id)
                            access person as p by index person_age_name [(30), +inf) where (>= p.age 30)  [cost 200]""",
                explain("(limit (sort (filter (scan person p) (>= p.age 30)) (asc p.name) (desc p.id)) 10 5)"));
        assertEquals("""
                        fetch p.team
                          sort (asc p.age)
                            access person as p by table scan  [cost 1000]""",
                explain("(fetch (sort (scan person p) (asc p.age)) (p team))"));
        assertEquals("""
                        project (n p.name) (a (+ p.age 1)) as q
                          access person as p by table scan  [cost 1000]""",
                explain("(project (scan person p) q (n p.name) (a (+ p.age 1)))"));
        assertEquals("""
                        filter (> q.a 2)
                          project (n p.name) (a (+ p.age 1)) as q
                            access person as p by table scan  [cost 1000]""",
                explain("(filter (project (scan person p) q (n p.name) (a (+ p.age 1))) (> q.a 2))"),
                "a filter over a projection stays above it");
    }

    @Test
    void underIsOneRange() {
        assertEquals("access order_ as o by under " + TEAM_ID + " where (> o.total 100)  [cost 100]",
                explain("(filter (under order_ o (id \"" + TEAM_ID + "\")) (> o.total 100))"));
    }

    @Test
    void theAnalyserRefusesWhatDoesNotResolveOrType() {
        for (String bad : new String[] {
                "(scan nosuch p)",
                "(filter (scan person p) (= p.nosuch 1))",
                "(filter (scan person p) (+ p.age 1))",
                "(filter (scan person p) (= q.age 1))",
                "(sort (scan person p) (asc p.doc))",
                "(scan flag f)",
                "(under person p (id \"" + TEAM_ID + "\"))",
                "(under order_ o (int4 1))",
                "(fetch (scan person p) (p name))",
                "(fetch (scan person p) (q team))",
                "(join inner (scan person p) (scan team t) (< p.age 1))",
                "(join inner (scan person p) (scan team p) (= p.team p.id))",
                "(join inner (scan person p) (scan team t) (= p.name 1))",
                "(follow (scan person p) p name t inner)",
                "(follow (scan person p) q team t inner)",
                "(with (scan team t) t flag f)",
                "(with (scan person p) p team f)",
                "(group (scan person p) g (keys) (aggs (s sum p.name)))",
                "(group (scan person p) g (keys (k p.age)) (aggs (k count)))",
                "(group (scan person p) g (keys) (aggs (m max p.doc)))",
                "(project (scan person p) q (n p.name) (n p.age))"}) {
            assertThrows(EngineException.class, () -> plan(bad), bad);
        }
        // A fetch must see what it fetches from in the result.
        Rel hidden = new Rel.Project(new Rel.Fetch(new Rel.Scan("person", "p"),
                List.of(new Rel.FetchPath("p", List.of("team")))),
                List.of(new Rel.Named("n", IrText.parseExpr("p.name"))), "q");
        EngineException x = assertThrows(EngineException.class,
                () -> Planner.plan(hidden, SCHEMA, PlannerTest::indexes, Planner.Chooser.CHEAPEST));
        assertTrue(x.getMessage().contains("under a projection"), x.getMessage());
    }

    @Test
    void joinsFollowsExtensionsAndGroupsPlanAsWritten() {
        assertEquals("""
                        hash-join inner on (= p.team t.id) build right
                          access person as p by table scan  [cost 1000]
                          access team as t by table scan  [cost 1000]""",
                explain("(join inner (scan person p) (scan team t) (= p.team t.id))"), "equal estimates: right");
        assertEquals("""
                        hash-join inner on (= t.id p.team) build left
                          access team as t by id %s where (= t.id (id "%s"))  [cost 1]
                          access person as p by table scan  [cost 1000]""".formatted(TEAM_ID, TEAM_ID),
                explain("(join inner (filter (scan team t) (= t.id (id \"" + TEAM_ID + "\"))) (scan person p) "
                        + "(= t.id p.team))"), "the smaller side is built");
        assertEquals("""
                        filter (or (is-null t.name) (> p.age 3))
                          hash-join left on (= p.team t.id) build right
                            access person as p by index person_age_name [(30), +inf) where (>= p.age 30)  [cost 200]
                            access team as t by table scan  [cost 1000]""",
                explain("(filter (join left (scan person p) (scan team t) (= p.team t.id)) "
                        + "(and (>= p.age 30) (or (is-null t.name) (> p.age 3))))"),
                "a conjunct on the left side alone is pushed into it");
        assertEquals("""
                        follow p.team as t left
                          access person as p by index person_email = ("a@x") where (= p.email "a@x")  [cost 1]""",
                explain("(filter (follow (scan person p) p team t left) (= p.email \"a@x\"))"));
        assertEquals("""
                        without p flag
                          with p flag as f
                            access person as p by table scan  [cost 1000]""",
                explain("(without (with (scan person p) p flag f) p flag)"));
        assertEquals("""
                        group (k p.age) (n count) (s sum p.age) (a avg p.age) as g
                          access person as p by table scan  [cost 1000]""",
                explain("(group (scan person p) g (keys (k p.age)) (aggs (n count) (s sum p.age) (a avg p.age)))"));
        Physical.Group g = (Physical.Group) plan("(group (scan person p) g (keys (k p.age)) "
                + "(aggs (n count) (s sum p.age) (a avg p.age) (m min p.name)))");
        assertEquals(List.of(ColumnType.INT4, ColumnType.INT8, ColumnType.INT8, ColumnType.DECIMAL, ColumnType.TEXT),
                g.scope().get("g").types());
    }

    @Test
    void everyCandidateIsOffered() {
        Physical.Access a = (Physical.Access) plan("(filter (scan person p) (and (= p.age 30) (= p.email \"x\")))");
        assertEquals(List.of("IndexScan", "IndexScan", "TableScan"),
                a.candidates().stream().map(c -> c.path().getClass().getSimpleName()).toList());
    }
}
