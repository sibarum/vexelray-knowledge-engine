package dev.vexelray.knowledge.query;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.GraphDef;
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
    static final TableDef REPORT = TableDef.builder("report").column("title", ColumnType.TEXT).build();
    static final TableDef AUTHORED = TableDef.builder("authored")
            .column("author", ColumnType.ID).notNull().references("person", DeleteRule.CASCADE).parent().source()
            .column("report", ColumnType.ID).notNull().references("report", DeleteRule.CASCADE).target()
            .column("year", ColumnType.INT4).build();
    static final TableDef KNOWS = TableDef.builder("knows")
            .column("from", ColumnType.ID).notNull().references("person", DeleteRule.CASCADE).source()
            .column("to", ColumnType.ID).notNull().references("person", DeleteRule.CASCADE).target()
            .column("since", ColumnType.INT4).build();
    static final TableDef FOLLOWS = TableDef.builder("follows")
            .column("a", ColumnType.ID).notNull().references("person", DeleteRule.CASCADE).source()
            .column("b", ColumnType.ID).notNull().references("person", DeleteRule.CASCADE).target().build();
    static final GraphDef ORG = new GraphDef("org", List.of("person", "team", "report"), List.of(
            GraphDef.Label.edge("authored"), GraphDef.Label.edge("knows"), GraphDef.Label.edge("follows"),
            GraphDef.Label.reference("person", "team")));

    static final Catalog.Schema SCHEMA;

    static {
        Map<String, Catalog.Table> byName = new HashMap<>();
        Map<Integer, Catalog.Table> byId = new HashMap<>();
        int next = 16;
        for (TableDef d : List.of(TEAM, PERSON, ORDER, FLAG, REPORT, AUTHORED, KNOWS, FOLLOWS)) {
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
        SCHEMA = new Catalog.Schema(Map.copyOf(byName), Map.copyOf(byId), Map.of("org", ORG));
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
    void eachLabelGetsItsAdjacencyPathInEachDirection() {
        String person = "\n  access person as p by table scan  [cost 1000]";
        assertEquals("expand p org person.team out by column person.team as t inner  [cost 1]" + person,
                explain("(expand (scan person p) p org (person.team) out - t inner)"), "a reference, out");
        assertEquals("expand t org person.team in by index person__team as p inner  [cost 20]\n"
                        + "  access team as t by table scan  [cost 1000]",
                explain("(expand (scan team t) t org (person.team) in - p inner)"), "a reference, in");
        assertEquals("expand p org authored out by subtree of authored as a r inner  [cost 10]" + person,
                explain("(expand (scan person p) p org (authored) out a r inner)"), "a co-located edge, out");
        assertEquals("expand r org authored in by index authored__report as p left  [cost 20]\n"
                        + "  access report as r by table scan  [cost 1000]",
                explain("(expand (scan report r) r org (authored) in - p left)"), "a co-located edge, in");
        assertEquals("expand p org knows out by index knows__from as k q inner  [cost 20]" + person,
                explain("(expand (scan person p) p org (knows) out k q inner)"), "an edge, out");
        assertEquals("expand p org knows in by index knows__to as q inner  [cost 20]" + person,
                explain("(expand (scan person p) p org (knows) in - q inner)"), "an edge, in");
        assertEquals("expand p org knows out by index knows__from, follows out by index follows__a, "
                        + "knows in by index knows__to, follows in by index follows__b as q left  [cost 80]" + person,
                explain("(expand (scan person p) p org (knows follows) both - q left)"), "both: out-edges, then in");
        assertEquals("""
                        distinct q.id
                          expand t org person.team in by index person__team as q inner  [cost 20]
                            expand p org person.team out by column person.team as t inner  [cost 1]
                              access person as p by index person_name = ("ada") where (= p.name "ada")  [cost 10]""",
                explain("(distinct (expand (expand (filter (scan person p) (= p.name \"ada\")) p org (person.team) "
                        + "out - t inner) t org (person.team) in - q inner) q.id)"),
                "a chain, the filter on its start pushed into the scan");
        assertEquals("""
                        filter (> k.since 3)
                          expand p org knows out by index knows__from as k q inner  [cost 20]
                            access person as p by index person_name = ("ada") where (= p.name "ada")  [cost 10]""",
                explain("(filter (expand (scan person p) p org (knows) out k q inner) "
                        + "(and (= p.name \"ada\") (> k.since 3)))"), "a conjunct on the start is pushed below the hop");
        Physical.Expand co = (Physical.Expand) plan("(expand (scan person p) p org (authored) out - r inner)");
        assertEquals(List.of("BySubtree", "ByReverseIndex"), co.legs().getFirst().candidates().stream()
                .map(c -> c.path().getClass().getSimpleName()).toList(), "a co-located edge has two paths out");
        assertEquals(List.of("p", "r"), List.copyOf(co.scope().keySet()));
        Physical.Expand forced = (Physical.Expand) Planner.plan(IrText.parseRel(
                "(expand (scan person p) p org (authored) out a r inner)"), SCHEMA, PlannerTest::indexes, cs -> 1);
        assertEquals(new Physical.ByReverseIndex("authored__author"), forced.legs().getFirst().path());
        assertEquals(List.of("p", "a", "r"), List.copyOf(forced.scope().keySet()));
    }

    @Test
    void aReachReadsItsLegsAtEachNode() {
        assertEquals("""
                        reach p org knows out by index knows__from, knows in by index knows__to depth 1..3 as q d  [cost 40]
                          access person as p by index person_name = ("ada") where (= p.name "ada")  [cost 10]""",
                explain("(reach (filter (scan person p) (= p.name \"ada\")) p org (knows) both 1 3 q d)"),
                "the plan's text example");
        assertEquals("""
                        filter (> d.depth 1)
                          reach p org knows out by index knows__from, follows out by index follows__a depth 0..64 as q d  [cost 40]
                            access person as p by index person_name = ("ada") where (= p.name "ada")  [cost 10]""",
                explain("(filter (reach (scan person p) p org (knows follows) out 0 64 q d) "
                        + "(and (= p.name \"ada\") (> d.depth 1)))"), "the start's conjunct pushed below the reach");
        Physical.Reach r = (Physical.Reach) plan("(reach (scan person p) p org (knows) in 0 2 q d)");
        assertEquals(List.of("p", "q", "d"), List.copyOf(r.scope().keySet()));
        assertEquals(List.of(ColumnType.INT4), r.scope().get("d").types());
        assertEquals("person", r.scope().get("q").table().def().name());
        Physical.Reach noDepth = (Physical.Reach) plan("(reach (scan person p) p org (knows) out 1 1 q -)");
        assertEquals(List.of("p", "q"), List.copyOf(noDepth.scope().keySet()));
    }

    @Test
    void theAnalyserRefusesTraversalsThatDoNotFitTheGraph() {
        record Case(String rel, String problem) {
        }
        for (Case c : List.of(
                new Case("(expand (scan person p) p nosuch (knows) out - q inner)", "no graph nosuch"),
                new Case("(expand (scan person p) p org (likes) out - q inner)", "graph org has no label likes"),
                new Case("(expand (scan person p) x org (knows) out - q inner)", "a hop from x"),
                new Case("(expand (project (scan person p) z (n p.name)) z org (knows) out - q inner)", "a hop from z"),
                new Case("(expand (scan order_ o) o org (knows) out - q inner)", "order_ is not a node of graph org"),
                new Case("(expand (scan team t) t org (knows) out - q inner)", "label knows does not lead from team"),
                new Case("(expand (scan team t) t org (person.team) out - q inner)",
                        "label person.team does not lead from team going out"),
                new Case("(expand (scan person p) p org (knows authored) out - q inner)", "reaches several node types"),
                new Case("(expand (scan person p) p org (person.team knows) both - q inner)",
                        "reaches several node types"),
                new Case("(expand (scan person p) p org (person.team) out e t inner)", "only along edges of one table"),
                new Case("(expand (scan person p) p org (knows follows) out e q inner)", "only along edges of one table"),
                new Case("(expand (scan person p) p org (knows) out - p inner)", "two sources are named p"),
                new Case("(distinct (scan person p) p.nosuch)", "no column p.nosuch"),
                new Case("(reach (scan person p) p org (authored) out 1 2 q -)",
                        "each label must lead from person back to person"),
                new Case("(reach (scan person p) p org (knows person.team) out 1 2 q -)", "reaches several node types"),
                new Case("(reach (scan team t) t org (person.team) in 1 2 q -)",
                        "each label must lead from team back to team"),
                new Case("(reach (scan person p) p org (knows) out 1 2 q p)", "two sources are named p"),
                new Case("(reach (scan order_ o) o org (knows) out 1 2 q -)", "order_ is not a node of graph org"))) {
            EngineException x = assertThrows(EngineException.class, () -> plan(c.rel()), c.rel());
            assertTrue(x.getMessage().contains(c.problem()), x.getMessage() + " / " + c.problem());
        }
    }

    @Test
    void everyCandidateIsOffered() {
        Physical.Access a = (Physical.Access) plan("(filter (scan person p) (and (= p.age 30) (= p.email \"x\")))");
        assertEquals(List.of("IndexScan", "IndexScan", "TableScan"),
                a.candidates().stream().map(c -> c.path().getClass().getSimpleName()).toList());
    }
}
