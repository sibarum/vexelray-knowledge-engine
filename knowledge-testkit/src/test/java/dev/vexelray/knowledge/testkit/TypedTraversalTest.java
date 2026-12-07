package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.Query;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.query.Result;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.graph.Authored;
import dev.vexelray.knowledge.testkit.graph.GraphSchema;
import dev.vexelray.knowledge.testkit.graph.Org_;
import dev.vexelray.knowledge.testkit.graph.Person;
import dev.vexelray.knowledge.testkit.graph.Person_;
import dev.vexelray.knowledge.testkit.graph.Report;
import dev.vexelray.knowledge.testkit.graph.Report_;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 3 plan §7.7 and §8.1, typed traversal: {@code Query.hop}, {@code hopIn} and {@code reach} along generated
 * {@code EdgeLabel}s give typed far nodes; {@code where}, {@code orderBy} and {@code fetch} after a traversal apply to
 * them, and a predicate before it to the start, even when both are of one type; {@code distinct} gives each once.
 * Over the testkit's {@code org} graph and {@link EdgeTest#world}.
 */
final class TypedTraversalTest {

    final List<Engine> open = new ArrayList<>();
    LocalDriver driver;
    Engine e;
    EdgeTest.World w;

    void open() throws IOException {
        driver = new LocalDriver();
        e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver);
        open.add(e);
        assertTrue(e.register(GraphSchema.INSTANCE).committed());
        w = EdgeTest.world(e);
    }

    @AfterEach
    void close() {
        for (Engine x : open) {
            x.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    <T> List<T> run(Query<T> q) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.query(q).list();
        }
    }

    static List<String> titles(List<Report> reports) {
        return reports.stream().map(Report::title).sorted().toList();
    }

    static List<String> names(List<Person> people) {
        return people.stream().map(Person::name).sorted().toList();
    }

    static Query<Person> named(String name) {
        return Query.from(Person_.TYPE).where(Person_.name.eq(name));
    }

    @Test
    void hopsGiveTypedFarNodes() throws IOException {
        open();
        assertEquals(List.of("r1", "r2"), titles(run(named("ada").hop(Org_.authored))), "Ada's reports");
        assertEquals(List.of("r1", "r2", "r2"), titles(run(Query.from(Person_.TYPE).hop(Org_.authored))),
                "once per edge");
        assertEquals(List.of("r1", "r2"), titles(run(Query.from(Person_.TYPE).hop(Org_.authored).distinct())),
                "each once");
        assertEquals(List.of("ada", "bob"), names(run(Query.from(Report_.TYPE).where(Report_.title.eq("r2"))
                .hopIn(Org_.authored))), "against the label: who authored r2");
        assertEquals(List.of("ada", "cy"), names(run(named("bob").hop(Org_.knows, Rel.Direction.BOTH))));
        assertEquals(List.of("r1"), titles(run(Query.from(Report_.TYPE).where(Report_.title.eq("r2"))
                .hop(Org_.cites))), "a reference");
        List<Authored> disputed = run(named("bob").hop(Org_.disputes));
        assertEquals(List.of(w.authored().getFirst()), disputed.stream().map(Authored::id).toList(),
                "an edge is a node: Bob disputes Ada's authorship of r1");
        assertEquals(w.ada(), disputed.getFirst().author());
    }

    @Test
    void whereBeforeATraversalIsTheStartsAndAfterItTheFarNodes() throws IOException {
        open();
        // Both stages are people: the first predicate is renamed to the start's binding, the second is the result's.
        Query<Person> q = named("bob").hop(Org_.knows, Rel.Direction.BOTH).where(Person_.name.eq("cy"));
        assertEquals(List.of("cy"), names(run(q)));
        assertEquals("(filter (expand (filter (scan person hop0_person) (= hop0_person.name \"bob\")) hop0_person org "
                + "(knows) both - person inner) (= person.name \"cy\"))", IrText.print(q.toRel()));
        // Order, limit and fetch are of the result.
        List<Report> ordered = run(Query.from(Person_.TYPE).hop(Org_.authored).orderBy(Report_.title.desc())
                .limit(2));
        assertEquals(List.of("r2", "r2"), ordered.stream().map(Report::title).toList());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Result<Report> fetched = t.query(named("bob").hop(Org_.authored).fetch(Report_.cites));
            Ref<Report> cited = fetched.list().getFirst().cites();
            assertEquals("r1", fetched.resolve(cited).title(), "the cited report, fetched with the result");
        }
    }

    @Test
    void reachGivesEachNodeOnce() throws IOException {
        open();
        assertEquals(List.of("bob", "cy"), names(run(named("ada").reach(Org_.knows, Rel.Direction.OUT, 1, 3))));
        assertEquals(List.of("ada", "bob", "cy"), names(run(named("ada").reach(Org_.knows, Rel.Direction.OUT, 0, 64))),
                "depth 0 is the start");
        assertEquals(List.of("cy"), names(run(named("ada").reach(Org_.knows, Rel.Direction.OUT, 2, 2))));
        assertEquals(List.of("ada", "bob"), names(run(named("cy").reach(Org_.knows, Rel.Direction.IN, 1, 5))));
        // From everyone, each person once overall.
        assertEquals(List.of("ada", "bob", "cy"), names(run(Query.from(Person_.TYPE)
                .reach(Org_.knows, Rel.Direction.BOTH, 1, 2).distinct())));
        // Chained: the reports of everyone Ada reaches, once each.
        assertEquals(List.of("r2"), titles(run(named("ada").reach(Org_.knows, Rel.Direction.OUT, 1, 3)
                .hop(Org_.authored).distinct())));
    }

    @Test
    void misuseIsRefusedWhileBuilding() {
        assertThrows(IllegalStateException.class, () -> Query.from(Person_.TYPE).orderBy(Person_.name.asc())
                .hop(Org_.authored), "an order is of the result: traverse first");
        assertThrows(IllegalStateException.class, () -> Query.from(Person_.TYPE).limit(3).hop(Org_.authored),
                "a limit is of the result: traverse first");
        assertThrows(IllegalStateException.class, () -> Query.from(Person_.TYPE).hop(Org_.knows, Rel.Direction.OUT)
                .under(Ref.of(dev.vexelray.knowledge.api.Id.of(1, 16, 0, 0))), "under is for the start");
        assertThrows(IllegalArgumentException.class, () -> named("ada").reach(Org_.knows, Rel.Direction.OUT, 1, 65));
        assertThrows(IllegalArgumentException.class, () -> named("ada").reach(Org_.knows, Rel.Direction.OUT, 2, 1));
    }
}
