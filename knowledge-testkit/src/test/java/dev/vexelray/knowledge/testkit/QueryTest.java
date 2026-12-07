package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.AuditRecord;
import dev.vexelray.knowledge.api.query.Query;
import dev.vexelray.knowledge.api.query.Result;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.shop.Currency;
import dev.vexelray.knowledge.testkit.shop.Customer;
import dev.vexelray.knowledge.testkit.shop.Customer_;
import dev.vexelray.knowledge.testkit.shop.Money;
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
import dev.vexelray.knowledge.testkit.tree.Account;
import dev.vexelray.knowledge.testkit.tree.Account_;
import dev.vexelray.knowledge.testkit.tree.Doc;
import dev.vexelray.knowledge.testkit.tree.Doc_;
import dev.vexelray.knowledge.testkit.tree.Folder;
import dev.vexelray.knowledge.testkit.tree.Folder_;
import dev.vexelray.knowledge.testkit.tree.Starred;
import dev.vexelray.knowledge.testkit.tree.Starred_;
import dev.vexelray.knowledge.testkit.tree.TreeSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slice 2 plan §6: typed queries over the generated metamodels, through the planner and executor. */
final class QueryTest {

    final List<Engine> open = new ArrayList<>();
    LocalDriver driver;

    Engine open() throws IOException {
        driver = new LocalDriver();
        Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, driver);
        open.add(e);
        assertTrue(e.register(ShopSchema.INSTANCE).committed());
        assertTrue(e.register(TreeSchema.INSTANCE).committed());
        return e;
    }

    @AfterEach
    void close() {
        for (Engine e : open) {
            e.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    @Test
    void typedQueriesFilterSortLimitAndFetch() throws IOException {
        Engine e = open();
        Ref<Team>[] teams = new Ref[2];
        assertTrue(EntityTest.commit(e, t -> {
            for (int i = 0; i < 2; i++) {
                teams[i] = t.newRef(Team_.TYPE);
                t.put(new Team(teams[i], "team" + i));
            }
            String[] names = {"dee", "ada", "cy", "bob", "eve", "fay"};
            for (int i = 0; i < names.length; i++) {
                t.put(new Person(t.newRef(Person_.TYPE), names[i], names[i] + "@x", 25 + 3 * i,
                        i == 1 ? null : teams[i % 2]));
            }
        }).committed());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Result<Person> r = t.query(Query.from(Person_.TYPE)
                    .where(Person_.age.ge(30).and(Person_.team.isNotNull()))
                    .orderBy(Person_.name.asc())
                    .limit(3)
                    .fetch(Person_.team));
            assertEquals(List.of("bob", "cy", "eve"), r.list().stream().map(Person::name).toList());
            for (Person p : r) {
                assertEquals(p.team(), r.resolve(p.team()).id(), "fetched with the result");
            }
            Result<Person> unfetched = t.query(Query.from(Person_.TYPE).where(Person_.name.eq("dee")));
            assertThrows(IllegalStateException.class, () -> unfetched.resolve(unfetched.list().getFirst().team()),
                    "never a read behind the caller's back");
            assertEquals("access person as person by index person_email = (\"eve@x\") where "
                            + "(= person.email \"eve@x\")  [cost 1]",
                    t.explain(Query.from(Person_.TYPE).where(Person_.email.eq("eve@x")).toRel()).toString().strip());
            assertEquals(List.of("fay", "eve"), t.query(Query.from(Person_.TYPE).orderBy(Person_.age.desc()).limit(2))
                    .list().stream().map(Person::name).toList());
            assertEquals(List.of("ada"), t.query(Query.from(Person_.TYPE).where(Person_.team.isNull())).list()
                    .stream().map(Person::name).toList());
            assertEquals(2, t.query(Query.from(Person_.TYPE).where(Person_.team.eq(teams[1]))).size());
            assertEquals(List.of("cy", "eve"), t.query(Query.from(Person_.TYPE).where(Person_.name.in("cy", "eve", "zed"))
                    .orderBy(Person_.name.asc())).list().stream().map(Person::name).toList());
        }
    }

    @Test
    void queriesSeeTheTransactionsOwnWritesAndEmbeddedEnums() throws IOException {
        Engine e = open();
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.put(new Product(t.newRef(Product_.TYPE), "p1", new Money(BigDecimal.ONE, Currency.EUR)));
            t.put(new Product(t.newRef(Product_.TYPE), "p2", new Money(new BigDecimal("2.50"), Currency.USD)));
            assertEquals(List.of("p2"), t.query(Query.from(Product_.TYPE).where(Product_.price_currency.eq(Currency.USD)))
                    .list().stream().map(Product::sku).toList(), "an enum compared as its name");
            assertEquals(List.of("p2"), t.query(Query.from(Product_.TYPE)
                    .where(Product_.price_amount.gt(new BigDecimal("1.0")))).list().stream().map(Product::sku).toList());
        }
    }

    @Test
    void typedWithAndWithoutFilterByExtension() throws IOException {
        Engine e = open();
        Ref<Account>[] acct = new Ref[1];
        assertTrue(EntityTest.commit(e, t -> {
            acct[0] = t.newRef(Account_.TYPE);
            t.put(new Account(acct[0], "a"));
            Ref<Folder> f = t.newRef(Folder_.TYPE);
            t.put(new Folder(f, acct[0], "f"));
            for (String title : List.of("x", "y", "z")) {
                Ref<Doc> d = t.newRef(Doc_.TYPE);
                t.put(new Doc(d, f, title, null));
                if (!title.equals("y")) {
                    t.promote(d, new Starred(title.equals("x") ? "ada" : "bob", null));
                }
            }
        }).committed());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(List.of("x", "z"), t.query(Query.from(Doc_.TYPE).with(Starred_.TYPE).orderBy(Doc_.title.asc()))
                    .list().stream().map(Doc::title).toList());
            assertEquals(List.of("x"), t.query(Query.from(Doc_.TYPE).with(Starred_.TYPE).where(Starred_.by.eq("ada")))
                    .list().stream().map(Doc::title).toList(), "the extension's columns can be filtered on");
            assertEquals(List.of("y"), t.query(Query.from(Doc_.TYPE).without(Starred_.TYPE)).list().stream()
                    .map(Doc::title).toList());
        }
    }

    @Test
    void everyQueryIsAuditedToTheSink() throws IOException {
        List<AuditRecord> records = new java.util.concurrent.CopyOnWriteArrayList<>();
        LocalDriver d = new LocalDriver();
        Engine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS.with(records::add), d);
        open.add(e);
        assertTrue(e.register(ShopSchema.INSTANCE).committed());
        assertTrue(EntityTest.commit(e, t -> {
            for (int i = 0; i < 5; i++) {
                t.put(new Person(t.newRef(Person_.TYPE), "p" + i, "p" + i + "@x", 20 + i, null));
            }
        }).committed());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Result<Person> r = t.query(Query.from(Person_.TYPE).where(Person_.email.eq("p3@x")));
            assertEquals(1, r.size());
            AuditRecord a = r.audit();
            assertEquals(records.getLast(), a, "the record that went to the sink");
            if (e instanceof ShardEngine) {
                assertSame(a, records.getLast(), "the same record, in process");
            }
            assertEquals(t.snapshot(), a.snapshot());
            assertEquals(List.of("person_email"), a.indexes());
            assertEquals(1, a.rows());
            assertTrue(a.query().startsWith("(filter (scan person person)"), a.query());
            assertEquals("access person as person", a.operators().getFirst().operator());
            assertEquals(1, a.operators().getFirst().rows());
            assertTrue(a.nanos() > 0 && a.plan().toString().contains("by index person_email"), a.plan().toString());
        }
        d.close();
    }

    @Test
    void fetchPathsFollowSeveralReferencesAndUnderIsARange() throws IOException {
        Engine e = open();
        Ref<Customer>[] c = new Ref[1];
        Ref<Account>[] acct = new Ref[1];
        assertTrue(EntityTest.commit(e, t -> {
            c[0] = t.newRef(Customer_.TYPE);
            t.put(new Customer(c[0], "carol"));
            Ref<Product> p = t.newRef(Product_.TYPE);
            t.put(new Product(p, "sku", new Money(BigDecimal.TEN, Currency.EUR)));
            Ref<Order> o = t.newRef(Order_.TYPE);
            t.put(new Order(o, c[0], BigDecimal.TEN, List.of()));
            for (int i = 0; i < 3; i++) {
                t.put(new OrderLine(t.newRef(OrderLine_.TYPE), o, p, i));
            }
            acct[0] = t.newRef(Account_.TYPE);
            t.put(new Account(acct[0], "a"));
            Ref<Folder> f = t.newRef(Folder_.TYPE);
            t.put(new Folder(f, acct[0], "f"));
            for (String title : List.of("b", "a", "c")) {
                t.put(new Doc(t.newRef(Doc_.TYPE), f, title, null));
            }
        }).committed());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Result<OrderLine> r = t.query(Query.from(OrderLine_.TYPE).fetch(OrderLine_.order, Order_.customer));
            assertEquals(3, r.size());
            OrderLine first = r.list().getFirst();
            Order o = r.resolve(first.order());
            assertEquals("carol", r.resolve(o.customer()).name(), "two levels, loaded after the result");
            assertSame(o, r.resolve(r.list().get(1).order()), "each entity loaded once");
            assertEquals(List.of("a", "b", "c"), t.query(Query.from(Doc_.TYPE).under(acct[0]).orderBy(Doc_.title.asc()))
                    .list().stream().map(Doc::title).toList());
            assertTrue(t.explain(Query.from(Doc_.TYPE).under(acct[0]).toRel()).toString().contains("by under"));
            assertThrows(EngineException.class, () -> t.query(Query.from(Account_.TYPE).under(acct[0])),
                    "an account is not below an account");
        }
    }
}
