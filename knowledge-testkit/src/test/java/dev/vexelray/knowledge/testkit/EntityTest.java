package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Json;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.shop.Currency;
import dev.vexelray.knowledge.testkit.shop.Customer;
import dev.vexelray.knowledge.testkit.shop.Customer_;
import dev.vexelray.knowledge.testkit.shop.Everything;
import dev.vexelray.knowledge.testkit.shop.Everything_;
import dev.vexelray.knowledge.testkit.shop.Money;
import dev.vexelray.knowledge.testkit.shop.Node;
import dev.vexelray.knowledge.testkit.shop.Node_;
import dev.vexelray.knowledge.testkit.shop.Order;
import dev.vexelray.knowledge.testkit.shop.OrderLine;
import dev.vexelray.knowledge.testkit.shop.OrderLine_;
import dev.vexelray.knowledge.testkit.shop.Order_;
import dev.vexelray.knowledge.testkit.shop.Person;
import dev.vexelray.knowledge.testkit.shop.Person_;
import dev.vexelray.knowledge.testkit.shop.Product;
import dev.vexelray.knowledge.testkit.shop.Product_;
import dev.vexelray.knowledge.testkit.shop.ShopSchema;
import dev.vexelray.knowledge.testkit.shop.Team;
import dev.vexelray.knowledge.testkit.shop.Team_;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.1: entities through the engine, with the processor's generated codecs; references and each delete
 * rule; a reference of the wrong classifier; references to entities created in the same transaction; check
 * constraints; and the guards, a delete racing a new reference in either order.
 */
final class EntityTest {

    final FaultyFileIO io = new FaultyFileIO();
    final List<ShardEngine> open = new ArrayList<>();
    LocalDriver driver;

    ShardEngine open() throws IOException {
        driver = new LocalDriver();
        ShardEngine e = ShardEngine.open(io, EngineTest.SETTINGS, driver);
        open.add(e);
        assertTrue(e.register(ShopSchema.INSTANCE).committed());
        return e;
    }

    @AfterEach
    void close() {
        for (ShardEngine e : open) {
            e.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    static Outcome commit(ShardEngine e, Consumer<Txn> body) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            body.accept(t);
            return t.commit(CommitOptions.none());
        }
    }

    static <T> Optional<T> read(ShardEngine e, Ref<T> ref) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.get(ref);
        }
    }

    static String violated(Outcome o) {
        return assertInstanceOf(Outcome.ConstraintViolated.class, o, "expected a violation").constraint();
    }

    // ---- codecs ----

    static Everything random(Ref<Everything> id, Random r) {
        byte[] bytes = new byte[r.nextInt(5)];
        r.nextBytes(bytes);
        return new Everything(id, r.nextBoolean(), r.nextBoolean() ? null : r.nextBoolean(), r.nextInt(),
                r.nextBoolean() ? null : r.nextInt(), r.nextLong(), r.nextGaussian() * 1e6, "s" + r.nextInt(100),
                r.nextBoolean() ? null : bytes, r.nextBoolean() ? null : new UUID(r.nextLong(), r.nextLong()),
                r.nextBoolean() ? null : ColumnType.fromMicros(r.nextLong() % 4_000_000_000_000_000L),
                r.nextBoolean() ? null : BigDecimal.valueOf(r.nextLong(), r.nextInt(20) - 5),
                r.nextBoolean() ? null : Json.parse("{\"k\":[1,2.50,\"x\",null,{\"b\":true}]}"),
                r.nextBoolean() ? null : Id.of(r.nextLong() >>> 17, r.nextInt(0x10000), 1, 2),
                r.nextBoolean() ? null : Arrays.asList(1, null, r.nextInt()),
                r.nextBoolean() ? null : List.of(bytes, new byte[] {1}),
                r.nextBoolean() ? null : Currency.values()[r.nextInt(2)],
                new Everything.Outer("label" + r.nextInt(9),
                        new Everything.Inner(r.nextBoolean() ? null : r.nextLong(),
                                r.nextBoolean() ? null : List.of("a", "b"))));
    }

    /** Equal as stored: compares the generated rows, which compare byte arrays by content. */
    static void assertSame(Everything want, Everything got) {
        assertEquals(want.id(), got.id());
        assertEquals(Everything_.TYPE.toRow(want), Everything_.TYPE.toRow(got));
    }

    @Test
    void theGeneratedCodecRoundTripsEveryComponent() throws IOException {
        ShardEngine e = open();
        Random r = new Random(1);
        List<Everything> all = new ArrayList<>();
        assertTrue(commit(e, t -> {
            for (int i = 0; i < 200; i++) {
                Everything x = random(t.newRef(Everything_.TYPE), r);
                t.put(x);
                assertSame(x, t.get(x.id()).orElseThrow());                 // its own write
                all.add(x);
            }
        }).committed());
        for (Everything x : all) {
            assertSame(x, read(e, x.id()).orElseThrow());
        }
        assertEquals(ColumnType.INT8, e.table("everything").orElseThrow().columns().get(17).type());
        assertEquals("outer_inner_n", e.table("everything").orElseThrow().columns().get(17).name());
        Everything x = all.getFirst();
        Everything withNullEmbedded = new Everything(x.id(), x.b(), x.nb(), x.i(), x.ni(), x.l(), x.d(), x.s(),
                x.bytes(), x.uuid(), x.at(), x.dec(), x.json(), x.raw(), x.ints(), x.blobs(), x.currency(), null);
        assertThrows(EngineException.class, () -> commit(e, t -> t.put(withNullEmbedded)));
    }

    @Test
    void entitiesAreWrittenReadAndDeletedByReference() throws IOException {
        ShardEngine e = open();
        Ref<Team>[] core = new Ref[1];
        assertTrue(commit(e, t -> {
            core[0] = t.newRef(Team_.TYPE);
            assertEquals(Optional.empty(), t.get(core[0]), "allocated, not yet written");
            t.put(new Team(core[0], "core"));
        }).committed());
        assertEquals(Optional.of(new Team(core[0], "core")), read(e, core[0]));
        assertTrue(commit(e, t -> t.put(new Team(core[0], "kernel"))).committed());
        assertEquals("kernel", read(e, core[0]).orElseThrow().name());
        assertTrue(commit(e, t -> t.delete(core[0])).committed());
        assertEquals(Optional.empty(), read(e, core[0]));

        // The untyped API sees the same rows.
        Ref<Product>[] p = new Ref[1];
        assertTrue(commit(e, t -> {
            p[0] = t.newRef(Product_.TYPE);
            t.put(new Product(p[0], "sku-1", new Money(new BigDecimal("9.90"), Currency.EUR)));
        }).committed());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(Row.of("sku-1", new BigDecimal("9.90"), "EUR"), t.get("product", p[0].id()).orElseThrow());
        }

        // A reference with another type's classifier is refused before it is written.
        assertThrows(EngineException.class, () -> commit(e, t -> t.put(new Team(Ref.of(p[0].id()), "x"))));
        // An entity the decimal bound refuses.
        assertThrows(EngineException.class, () -> commit(e, t -> t.put(new Order(t.newRef(Order_.TYPE),
                t.newRef(Customer_.TYPE), new BigDecimal("1.234"), List.of()))));
        // A record that is not registered.
        record Stray(int x) {
        }
        assertThrows(EngineException.class, () -> commit(e, t -> t.put(new Stray(1))));
    }

    @Test
    void referencesMustResolveWhenTheTransactionCommits() throws IOException {
        ShardEngine e = open();
        // Created in the same transaction, the referrer first: resolved at commit.
        Ref<Team>[] team = new Ref[1];
        Ref<Person>[] ada = new Ref[1];
        assertTrue(commit(e, t -> {
            team[0] = t.newRef(Team_.TYPE);
            ada[0] = t.newRef(Person_.TYPE);
            t.put(new Person(ada[0], "Ada", "ada@x", 36, team[0]));
            t.put(new Team(team[0], "core"));
        }).committed());
        // A team that was never written.
        String v = violated(commit(e, t -> t.put(new Person(t.newRef(Person_.TYPE), "Bob", null, 30,
                t.newRef(Team_.TYPE)))));
        assertTrue(v.contains("person.team") && v.contains("does not exist"), v);
        // A team deleted in the same transaction before the reference to it is written. (Deleted after, SET_NULL
        // clears the reference.) Seen from the team, its delete is refused; from the person, its team is missing.
        String missing = violated(commit(e, t -> {
            Ref<Team> g = t.newRef(Team_.TYPE);
            t.put(new Team(g, "gone"));
            t.delete(g);
            t.put(new Person(t.newRef(Person_.TYPE), "Cy", null, 30, g));
        }));
        assertTrue(missing.contains("does not exist") || missing.contains("person.team of"), missing);
        Ref<Person>[] cy = new Ref[1];
        assertTrue(commit(e, t -> {
            Ref<Team> gone = t.newRef(Team_.TYPE);
            t.put(new Team(gone, "gone"));
            cy[0] = t.newRef(Person_.TYPE);
            t.put(new Person(cy[0], "Cy", null, 30, gone));
            t.delete(gone);
        }).committed());
        assertEquals(null, read(e, cy[0]).orElseThrow().team());
        // Two entities referring to each other, created together.
        assertTrue(commit(e, t -> {
            Ref<Node> a = t.newRef(Node_.TYPE);
            Ref<Node> b = t.newRef(Node_.TYPE);
            t.put(new Node(a, "a", b));
            t.put(new Node(b, "b", a));
        }).committed());
    }

    @Test
    void restrictRefusesADeleteWhileAnythingRefersToIt() throws IOException {
        ShardEngine e = open();
        Ref<Product>[] p = new Ref[1];
        Ref<OrderLine>[] line = new Ref[1];
        assertTrue(commit(e, t -> {
            p[0] = t.newRef(Product_.TYPE);
            t.put(new Product(p[0], "sku", new Money(BigDecimal.ONE, Currency.USD)));
            Ref<Customer> c = t.newRef(Customer_.TYPE);
            t.put(new Customer(c, "c"));
            Ref<Order> o = t.newRef(Order_.TYPE);
            t.put(new Order(o, c, BigDecimal.TEN, List.of("rush")));
            line[0] = t.newRef(OrderLine_.TYPE);
            t.put(new OrderLine(line[0], o, p[0], 2));
        }).committed());
        String v = violated(commit(e, t -> t.delete(p[0])));
        assertTrue(v.contains("restricted") && v.contains("order_line.product"), v);
        assertTrue(read(e, p[0]).isPresent());
        // Both orders within one transaction are fine: what counts is the final state.
        assertTrue(commit(e, t -> {
            t.delete(p[0]);
            t.delete(line[0]);
        }).committed());
        assertEquals(Optional.empty(), read(e, p[0]));
    }

    @Test
    void cascadeDeletesReferrersRecursively() throws IOException {
        ShardEngine e = open();
        Ref<Customer>[] c = new Ref[1];
        List<Ref<?>> below = new ArrayList<>();
        assertTrue(commit(e, t -> {
            Ref<Product> p = t.newRef(Product_.TYPE);
            t.put(new Product(p, "sku", new Money(BigDecimal.ONE, Currency.USD)));
            c[0] = t.newRef(Customer_.TYPE);
            t.put(new Customer(c[0], "c"));
            for (int i = 0; i < 3; i++) {
                Ref<Order> o = t.newRef(Order_.TYPE);
                t.put(new Order(o, c[0], BigDecimal.valueOf(i), List.of()));
                below.add(o);
                for (int k = 0; k < 2; k++) {
                    Ref<OrderLine> l = t.newRef(OrderLine_.TYPE);
                    t.put(new OrderLine(l, o, p, k));
                    below.add(l);
                }
            }
        }).committed());
        assertTrue(commit(e, t -> t.delete(c[0])).committed());
        for (Ref<?> r : below) {
            assertEquals(Optional.empty(), read(e, r), r.toString());
        }
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor cur = t.scanIndex("order_line__order", KeyRange.all())) {
            assertFalse(cur.next(), "the reverse index follows the rows");
        }
        // A cycle cascades without looping.
        Ref<Node>[] a = new Ref[1];
        assertTrue(commit(e, t -> {
            a[0] = t.newRef(Node_.TYPE);
            Ref<Node> b = t.newRef(Node_.TYPE);
            Ref<Node> d = t.newRef(Node_.TYPE);
            t.put(new Node(a[0], "a", b));
            t.put(new Node(b, "b", d));
            t.put(new Node(d, "d", a[0]));
        }).committed());
        assertTrue(commit(e, t -> t.delete(a[0])).committed());
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor cur = t.scan("node")) {
            assertFalse(cur.next());
        }
    }

    @Test
    void setNullClearsTheReferences() throws IOException {
        ShardEngine e = open();
        Ref<Team>[] team = new Ref[1];
        Ref<Person>[] people = new Ref[3];
        assertTrue(commit(e, t -> {
            team[0] = t.newRef(Team_.TYPE);
            t.put(new Team(team[0], "core"));
            for (int i = 0; i < 3; i++) {
                people[i] = t.newRef(Person_.TYPE);
                t.put(new Person(people[i], "p" + i, "p" + i + "@x", 20 + i, team[0]));
            }
        }).committed());
        assertTrue(commit(e, t -> t.delete(team[0])).committed());
        for (Ref<Person> p : people) {
            Person got = read(e, p).orElseThrow();
            assertEquals(null, got.team(), got.toString());
        }
    }

    @Test
    void checksHoldForTheRowsCommitted() throws IOException {
        ShardEngine e = open();
        String v = violated(commit(e, t -> t.put(new Person(t.newRef(Person_.TYPE), "kid", null, 10, null))));
        assertTrue(v.contains("person.adult"), v);
        assertTrue(commit(e, t -> {
            Ref<Person> p = t.newRef(Person_.TYPE);
            t.put(new Person(p, "kid", null, 10, null));             // broken only on the way
            t.put(new Person(p, "kid", null, 18, null));
        }).committed());
        // Unknown is not false: a null passes, as in SQL.
        e.ddl(Ddl.createTable(TableDef.builder("reading").column("value", ColumnType.INT4)
                .check("positive", "(> value 0)").build()));
        assertTrue(commit(e, t -> t.insert("reading", Row.of((Object) null))).committed());
        assertTrue(violated(commit(e, t -> t.insert("reading", Row.of(-1)))).contains("reading.positive"));
    }

    @Test
    void schemaChangesKeepReferencesWhole() throws IOException {
        ShardEngine e = open();
        assertThrows(EngineException.class, () -> e.ddl(Ddl.createTable(TableDef.builder("loose")
                .column("to", ColumnType.ID).references("nowhere", DeleteRule.RESTRICT).build())), "no such target");
        assertThrows(EngineException.class, () -> e.ddl(Ddl.createTable(TableDef.builder("odd")
                .column("x", ColumnType.INT4).check("c", "(+ x 1)").build())), "a check that is not bool");
        assertThrows(EngineException.class, () -> e.ddl(Ddl.dropTable("team")), "person refers to team");
        // A table referring to itself may be dropped.
        e.ddl(Ddl.createTable(TableDef.builder("tree").column("up", ColumnType.ID)
                .references("tree", DeleteRule.CASCADE).build()));
        assertTrue(e.ddl(Ddl.dropTable("tree")).committed());
    }

    // ---- guards: a delete racing a new reference ----

    /** The delete rules as the shop has them: the referrer's table, how to make one, and how to delete the target. */
    enum Rule { RESTRICT, CASCADE, SET_NULL }

    /**
     * Two transactions from snapshots before either commits: one adds a reference to an entity, the other deletes the
     * entity. Exactly one commits, in either order and whether or not they share a batch, and no reference dangles.
     */
    @Test
    void aDeleteRacingANewReferenceLosesOrWins() throws IOException {
        ShardEngine e = open();
        for (Rule rule : Rule.values()) {
            for (int order = 0; order < 3; order++) {
                Ref<?>[] target = new Ref[1];
                Ref<Product>[] product = new Ref[1];
                Ref<Order>[] someOrder = new Ref[1];
                assertTrue(commit(e, t -> {
                    product[0] = t.newRef(Product_.TYPE);
                    t.put(new Product(product[0], "sku-" + UUID.randomUUID(), new Money(BigDecimal.ONE, Currency.EUR)));
                    Ref<Customer> c = t.newRef(Customer_.TYPE);
                    t.put(new Customer(c, "c"));
                    someOrder[0] = t.newRef(Order_.TYPE);
                    t.put(new Order(someOrder[0], c, BigDecimal.ONE, List.of()));
                    switch (rule) {
                        case RESTRICT -> target[0] = product[0];
                        case CASCADE -> target[0] = c;
                        case SET_NULL -> {
                            Ref<Team> team = t.newRef(Team_.TYPE);
                            t.put(new Team(team, "t"));
                            target[0] = team;
                        }
                    }
                }).committed());
                Txn adder = e.begin(TxnOptions.snapshot());
                Txn deleter = e.begin(TxnOptions.snapshot());
                Ref<?>[] added = new Ref[1];
                switch (rule) {
                    case RESTRICT -> {
                        Ref<OrderLine> l = adder.newRef(OrderLine_.TYPE);
                        adder.put(new OrderLine(l, someOrder[0], product[0], 1));
                        added[0] = l;
                    }
                    case CASCADE -> {
                        @SuppressWarnings("unchecked") Ref<Customer> c = (Ref<Customer>) target[0];
                        Ref<Order> o = adder.newRef(Order_.TYPE);
                        adder.put(new Order(o, c, BigDecimal.TEN, List.of()));
                        added[0] = o;
                    }
                    case SET_NULL -> {
                        @SuppressWarnings("unchecked") Ref<Team> team = (Ref<Team>) target[0];
                        Ref<Person> p = adder.newRef(Person_.TYPE);
                        adder.put(new Person(p, "p", null, 40, team));
                        added[0] = p;
                    }
                }
                deleter.delete(target[0]);
                Outcome a;
                Outcome d;
                if (order == 0) {
                    a = adder.commit(CommitOptions.none());
                    d = deleter.commit(CommitOptions.none());
                } else if (order == 1) {
                    d = deleter.commit(CommitOptions.none());
                    a = adder.commit(CommitOptions.none());
                } else {
                    CompletableFuture<Outcome> fa = adder.commitAsync(CommitOptions.none());
                    CompletableFuture<Outcome> fd = deleter.commitAsync(CommitOptions.none());
                    a = fa.join();
                    d = fd.join();
                }
                String what = rule + " order " + order + ": adder " + a + ", deleter " + d;
                assertTrue(a.committed() != d.committed(), what);
                assertInstanceOf(Outcome.Conflict.class, a.committed() ? d : a, what);
                // No reference dangles.
                Optional<?> addedNow = read(e, added[0]);
                Optional<?> targetNow = read(e, target[0]);
                if (addedNow.isPresent() && addedNow.get() instanceof Person p) {
                    assertTrue(p.team() == null || targetNow.isPresent(), what);
                } else if (addedNow.isPresent()) {
                    assertTrue(targetNow.isPresent(), what);
                }
                assertEquals(a.committed(), targetNow.isPresent(), what);
            }
        }
    }
}
