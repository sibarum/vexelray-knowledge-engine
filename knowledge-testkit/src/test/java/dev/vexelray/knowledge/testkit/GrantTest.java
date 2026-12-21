package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.tree.Account;
import dev.vexelray.knowledge.testkit.tree.Account_;
import dev.vexelray.knowledge.testkit.tree.Comment;
import dev.vexelray.knowledge.testkit.tree.Comment_;
import dev.vexelray.knowledge.testkit.tree.Doc;
import dev.vexelray.knowledge.testkit.tree.Doc_;
import dev.vexelray.knowledge.testkit.tree.Folder;
import dev.vexelray.knowledge.testkit.tree.Folder_;
import dev.vexelray.knowledge.testkit.tree.Starred;
import dev.vexelray.knowledge.testkit.tree.Starred_;
import dev.vexelray.knowledge.testkit.tree.TreeSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan W2: the grant matrix in process. Each read, write and query of a {@link Txn} is run as a role holding exactly
 * the grants it needs, which allows it; holding none, or all but one of them, or every other grant on every table, each
 * of which refuses it. Then what a role may see of the catalog (A-20), ownership of schema changes (A-22, A-4), and
 * access read at the transaction's snapshot (A-15). Row security is W3's.
 */
final class GrantTest {

    static final TableDef MEMO = TableDef.builder("memo")
            .column("title", ColumnType.TEXT).notNull()
            .column("secret", ColumnType.TEXT)
            .column("n", ColumnType.INT4)
            .index("memo_n", "n")
            .build();

    static final String DOC = Doc_.TYPE.table().name();
    static final String FOLDER = Folder_.TYPE.table().name();
    static final String COMMENT = Comment_.TYPE.table().name();
    static final String STARRED = Starred_.TYPE.table().name();
    static final String ACCOUNT = Account_.TYPE.table().name();
    static final List<String> TABLES = List.of("memo", DOC, FOLDER, COMMENT, STARRED, ACCOUNT);

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine engine;
    Engine owner;
    Security security;
    int roles;

    /** What the cases act on, written by {@code $owner}. */
    Id memo;
    /** An ID of memo's that no row has: inserted, never committed. */
    Id missing;
    Ref<Account> account;
    Ref<Folder> folder1;
    Ref<Folder> folder2;
    Ref<Doc> doc1;
    Ref<Doc> doc2;

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        engine = Hosts.open(io, EngineTest.SETTINGS, driver);
        owner = engine;
        security = owner.security();
        assertTrue(owner.register(TreeSchema.INSTANCE).committed());
        assertTrue(owner.ddl(Ddl.createTable(MEMO)).committed());
        assertTrue(owner.ddl(Ddl.createGraph(new GraphDef("g", List.of(DOC, FOLDER),
                List.of(GraphDef.Label.reference(DOC, "folder"))))).committed());
        Object[] made = new Object[6];
        assertTrue(EntityTest.commit(owner, t -> {
            made[0] = t.insert("memo", Row.of("hello", "s", 1));
            Ref<Account> a = t.newRef(Account_.TYPE);
            t.put(new Account(a, "a"));
            Ref<Folder> f1 = t.newRef(Folder_.TYPE);
            Ref<Folder> f2 = t.newRef(Folder_.TYPE);
            t.put(new Folder(f1, a, "f1"));
            t.put(new Folder(f2, a, "f2"));
            Ref<Doc> d1 = t.newRef(Doc_.TYPE);
            Ref<Doc> d2 = t.newRef(Doc_.TYPE);
            t.put(new Doc(d1, f1, "one", null));
            t.put(new Doc(d2, f1, "two", null));
            t.put(new Comment(t.newRef(Comment_.TYPE), d2, "nice"));
            t.promote(d2, new Starred("ada", null));
            made[1] = a;
            made[2] = f1;
            made[3] = f2;
            made[4] = d1;
            made[5] = d2;
        }).committed());
        memo = (Id) made[0];
        try (Txn t = owner.begin(TxnOptions.snapshot())) {
            missing = t.insert("memo", Row.of("never", null, 0));
        }
        account = cast(made[1]);
        folder1 = cast(made[2]);
        folder2 = cast(made[3]);
        doc1 = cast(made[4]);
        doc2 = cast(made[5]);
    }

    @SuppressWarnings("unchecked")
    static <T> T cast(Object o) {
        return (T) o;
    }

    @AfterEach
    void close() {
        engine.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    // ---- the matrix ----

    /** One grant a case needs: a table's, or a column's. */
    record Need(String table, String column, Action action) {
        static Need of(Action action, String table) {
            return new Need(table, null, action);
        }

        static Need of(Action action, String table, String column) {
            return new Need(table, column, action);
        }
    }

    /** An operation, run in a transaction of the role's that is never committed, with the grants it needs. */
    record Case(String name, List<Need> needs, BiConsumer<GrantTest, Txn> op) {
    }

    List<Case> cases() {
        return List.of(
                new Case("get", List.of(Need.of(Action.SELECT, "memo")), (x, t) -> t.get("memo", x.memo)),
                new Case("scan", List.of(Need.of(Action.SELECT, "memo")), (x, t) -> drain(t.scan("memo"))),
                new Case("scanIndex", List.of(Need.of(Action.SELECT, "memo")),
                        (x, t) -> drain(t.scanIndex("memo_n", KeyRange.equal(1)))),
                new Case("insert", List.of(Need.of(Action.INSERT, "memo")),
                        (x, t) -> t.insert("memo", Row.of("new", null, 2))),
                new Case("update one column", List.of(Need.of(Action.UPDATE, "memo", "title")),
                        (x, t) -> t.update("memo", x.memo, Row.of("changed", "s", 1))),
                new Case("update two columns", List.of(Need.of(Action.UPDATE, "memo", "title"),
                        Need.of(Action.UPDATE, "memo", "n")),
                        (x, t) -> t.update("memo", x.memo, Row.of("changed", "s", 7))),
                new Case("update a missing row inserts", List.of(Need.of(Action.INSERT, "memo")),
                        (x, t) -> t.update("memo", x.missing, Row.of("new", null, 3))),
                new Case("delete", List.of(Need.of(Action.DELETE, "memo")), (x, t) -> t.delete("memo", x.memo)),
                new Case("query a column", List.of(Need.of(Action.SELECT, "memo", "title")),
                        (x, t) -> t.query(IrText.parseRel("(project (scan memo m) out (t m.title))"))),
                new Case("query a filter", List.of(Need.of(Action.SELECT, "memo", "title"),
                        Need.of(Action.SELECT, "memo", "n")),
                        (x, t) -> t.query(IrText.parseRel("(project (filter (scan memo m) (= m.n 1)) out (t m.title))"))),
                new Case("query whole rows", List.of(Need.of(Action.SELECT, "memo")),
                        (x, t) -> t.query(IrText.parseRel("(scan memo m)"))),
                new Case("follow", List.of(Need.of(Action.SELECT, DOC, "folder"), Need.of(Action.SELECT, FOLDER, "name")),
                        (x, t) -> t.query(IrText.parseRel("(project (follow (scan " + DOC + " d) d folder f inner) out "
                                + "(n f.name))"))),
                new Case("hop", List.of(Need.of(Action.SELECT, DOC, "folder"), Need.of(Action.SELECT, FOLDER, "name")),
                        (x, t) -> t.query(IrText.parseRel("(project (expand (scan " + DOC + " d) d g (" + DOC
                                + ".folder) out - f inner) out (n f.name))"))),
                new Case("fetch", List.of(Need.of(Action.SELECT, COMMENT), Need.of(Action.SELECT, DOC)),
                        (x, t) -> t.query(IrText.parseRel("(fetch (scan " + COMMENT + " c) (c doc))"))),
                new Case("entity get", List.of(Need.of(Action.SELECT, DOC)), (x, t) -> t.get(x.doc1)),
                new Case("entity put new", List.of(Need.of(Action.INSERT, DOC)),
                        (x, t) -> t.put(new Doc(t.newRef(Doc_.TYPE), x.folder1, "three", null))),
                new Case("entity put changed", List.of(Need.of(Action.UPDATE, DOC, "title")),
                        (x, t) -> t.put(new Doc(x.doc1, x.folder1, "uno", null))),
                // Its comment goes too, by CASCADE, and its star: the engine's own rules need no grant (§6.5).
                new Case("entity delete", List.of(Need.of(Action.DELETE, DOC)), (x, t) -> t.delete(x.doc2)),
                new Case("under", under(), (x, t) -> t.under(x.account, Doc_.TYPE)),
                new Case("scanUnder", under(),
                        (x, t) -> drain(t.scanUnder(DOC, x.account.id()))),
                new Case("reparent", List.of(Need.of(Action.UPDATE, DOC, "folder")),
                        (x, t) -> t.reparent(x.doc1, x.folder2)),
                new Case("promote", List.of(Need.of(Action.INSERT, STARRED)),
                        (x, t) -> t.promote(x.doc1, new Starred("bob", null))),
                new Case("extension", List.of(Need.of(Action.SELECT, STARRED)),
                        (x, t) -> t.extension(x.doc2, Starred_.TYPE)),
                new Case("demote", List.of(Need.of(Action.DELETE, STARRED)), (x, t) -> t.demote(x.doc2, Starred_.TYPE)));
    }

    /** What a subtree of docs under an account needs: {@code SELECT} on docs, and to see the tables above. */
    static List<Need> under() {
        return List.of(Need.of(Action.SELECT, DOC), Need.of(Action.SELECT, FOLDER, "name"),
                Need.of(Action.SELECT, ACCOUNT, "name"));
    }

    static void drain(RowCursor c) {
        while (c.next()) {
            c.row();
        }
        c.close();
    }

    /**
     * The engine as {@code role}, through the host, using the entity types {@code $owner} registered: across a link it
     * is a new client, which knows them only so, since a role may not register tables it may not see.
     */
    Engine as(String role) {
        Engine e = Hosts.as(owner, role);
        e.use(TreeSchema.INSTANCE);
        return e;
    }

    /** A new login role holding {@code grants}. */
    String role(Set<Need> grants) {
        String name = "r" + roles++;
        ok(new SecurityChange.CreateRole(Role.user(name)));
        for (Need n : grants) {
            ok(new SecurityChange.AddGrant(new Grant(name, n.table(), n.column(), n.action())));
        }
        return name;
    }

    void ok(SecurityChange change) {
        assertTrue(security.change(change).committed(), change.toString());
    }

    /** Runs {@code c} as a role holding {@code grants}; the exception it ended with, or null. */
    EngineException run(Case c, Set<Need> grants) {
        Engine as = as(role(grants));
        try (Txn t = as.begin(TxnOptions.snapshot())) {
            c.op().accept(this, t);
            t.snapshot();       // across a link a write is pipelined, and a refusal of it comes at the next wait
            return null;
        } catch (EngineException e) {
            return e;
        }
    }

    @Test
    void eachRequestIsAllowedExactlyWithTheGrantsItNeeds() {
        List<String> failures = new ArrayList<>();
        for (Case c : cases()) {
            Set<Need> needs = new LinkedHashSet<>(c.needs());
            EngineException with = run(c, needs);
            if (with != null) {
                failures.add(c.name() + ": refused with " + needs + ": " + with.getMessage());
            }
            if (run(c, Set.of()) == null) {
                failures.add(c.name() + ": allowed with no grants");
            }
            for (Need n : needs) {
                Set<Need> less = new LinkedHashSet<>(needs);
                less.remove(n);
                if (run(c, less) == null) {
                    failures.add(c.name() + ": allowed without " + n);
                }
            }
            // Every other action on every table: each table is seen, so the refusal is a denial, not an absence.
            Set<Need> others = new LinkedHashSet<>();
            for (String table : TABLES) {
                for (Action a : Action.values()) {
                    boolean needed = needs.stream().anyMatch(n -> n.table().equals(table) && n.action() == a);
                    if (!needed) {
                        others.add(Need.of(a, table));
                    }
                }
            }
            EngineException without = run(c, others);
            if (!(without instanceof AccessDenied)) {
                failures.add(c.name() + ": with every other grant, " + (without == null ? "allowed"
                        : "refused but not denied: " + without.getMessage()));
            }
        }
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }

    @Test
    void selectOnEveryColumnReadsWholeRows() {
        Set<Need> each = Set.of(Need.of(Action.SELECT, "memo", "title"), Need.of(Action.SELECT, "memo", "secret"),
                Need.of(Action.SELECT, "memo", "n"));
        for (Case c : cases()) {
            if (List.of("get", "scan", "scanIndex", "query whole rows").contains(c.name())) {
                assertEquals(null, run(c, each), c.name());
            }
        }
    }

    @Test
    void aColumnWithoutSelectRefusesTheQueryNamingItAndWholeRows() {
        Set<Need> some = Set.of(Need.of(Action.SELECT, "memo", "title"), Need.of(Action.SELECT, "memo", "n"));
        Engine as = as(role(some));
        try (Txn t = as.begin(TxnOptions.snapshot())) {
            assertEquals(1, t.query(IrText.parseRel("(project (filter (scan memo m) (= m.n 1)) out (t m.title))"))
                    .rows().size());
            AccessDenied named = assertThrows(AccessDenied.class, () -> t.query(IrText.parseRel(
                    "(project (scan memo m) out (s m.secret))")));
            assertTrue(named.getMessage().contains("memo.secret"), named.getMessage());
            assertThrows(AccessDenied.class, () -> t.query(IrText.parseRel(
                    "(project (filter (scan memo m) (is-null m.secret)) out (t m.title))")), "named in a filter");
            assertThrows(AccessDenied.class, () -> t.query(IrText.parseRel("(scan memo m)")), "a whole row");
            assertThrows(AccessDenied.class, () -> t.get("memo", memo));
            assertThrows(AccessDenied.class, () -> drain(t.scan("memo")));
        }
    }

    // ---- what a role sees (A-20) ----

    @Test
    void aTableWithNoGrantIsAbsent() {
        Engine none = as(role(Set.of()));
        assertTrue(none.table("memo").isEmpty());
        assertTrue(none.graph("g").isEmpty());
        try (Txn t = none.begin(TxnOptions.snapshot())) {
            assertEquals("no table memo", assertThrows(EngineException.class, () -> t.get("memo", memo)).getMessage());
            assertEquals("no table memo", assertThrows(EngineException.class,
                    () -> t.query(IrText.parseRel("(scan memo m)"))).getMessage());
            assertEquals("no index memo_n", assertThrows(EngineException.class,
                    () -> drain(t.scanIndex("memo_n", KeyRange.all()))).getMessage());
            assertFalse(assertThrows(EngineException.class, () -> t.get(doc1)) instanceof AccessDenied);
        }
        Engine some = as(role(Set.of(Need.of(Action.INSERT, "memo"))));
        assertEquals(MEMO.name(), some.table("memo").orElseThrow().name());
        assertTrue(some.graph("g").isEmpty(), "a graph is seen only with every table it names");
        Engine both = as(role(Set.of(Need.of(Action.SELECT, DOC, "title"),
                Need.of(Action.SELECT, FOLDER, "name"))));
        assertTrue(both.graph("g").isPresent());
    }

    @Test
    void aRoleSeesOnlyTheSecurityOfTablesItSees() {
        String r = role(Set.of(Need.of(Action.SELECT, DOC)));
        ok(new SecurityChange.AddGrant(Grant.on(r, Action.SELECT, "memo")));
        ok(new SecurityChange.RemoveGrant(Grant.on(r, Action.SELECT, "memo")));
        Security as = as(r).security();
        assertEquals(List.of(Grant.on(r, Action.SELECT, DOC)), as.grants(r));
        assertTrue(as.owner("memo").isEmpty());
        assertEquals(Role.OWNER, as.owner(DOC).orElseThrow());
    }

    // ---- schema changes (A-4, A-22) ----

    @Test
    void aRoleOwnsWhatItCreatesAndChangesOnlyThat() {
        String r = role(Set.of(Need.of(Action.SELECT, "memo")));
        Engine as = as(r);
        TableDef mine = TableDef.builder("mine").column("x", ColumnType.INT4).build();
        assertTrue(as.ddl(Ddl.createTable(mine)).committed());
        assertEquals(r, security.owner("mine").orElseThrow());
        assertTrue(as.ddl(Ddl.addColumn("mine", "y", ColumnType.TEXT)).committed());
        assertTrue(as.ddl(Ddl.addIndex("mine", new dev.vexelray.knowledge.api.IndexDef("mine_x", List.of("x"), false))).committed());
        try (Txn t = as.begin(TxnOptions.snapshot())) {
            t.insert("mine", Row.of(1, "a"));
            assertEquals(1, t.query(IrText.parseRel("(scan mine m)")).rows().size());
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        assertTrue(as.security().change(new SecurityChange.AddGrant(Grant.on(r, Action.SELECT, "mine")))
                .committed(), "an owner grants on its table");

        AccessDenied d = assertThrows(AccessDenied.class, () -> as.ddl(Ddl.addColumn("memo", "z", ColumnType.TEXT)));
        assertTrue(d.getMessage().contains("$owner owns"), d.getMessage());
        assertThrows(AccessDenied.class, () -> as.ddl(Ddl.dropTable("memo")));
        assertEquals("no table " + DOC, assertThrows(EngineException.class, () -> as.ddl(Ddl.dropTable(DOC)))
                .getMessage(), "a table it may not see is absent");
        assertThrows(AccessDenied.class, () -> as.ddl(Ddl.createGraph(new GraphDef("h", List.of("mine", "memo"),
                List.of()))), "a graph over a table it does not own");
        assertTrue(as.ddl(Ddl.createGraph(new GraphDef("h", List.of("mine"), List.of()))).committed());
        assertEquals("table bad.m references " + DOC + ": no table " + DOC, assertThrows(EngineException.class,
                () -> as.ddl(Ddl.createTable(TableDef.builder("bad").column("m", ColumnType.ID)
                        .references(DOC, dev.vexelray.knowledge.api.DeleteRule.RESTRICT).build()))).getMessage());
    }

    @Test
    void registeringAsARoleNeedsOwnershipOfWhatItChanges() {
        Engine as = as(role(Set.of(Need.of(Action.SELECT, DOC))));
        EngineException e = assertThrows(EngineException.class, () -> as.register(TreeSchema.INSTANCE));
        assertTrue(e.getMessage().startsWith("cannot register: table "), e.getMessage());
        assertTrue(e.getMessage().endsWith(" exists"), e.getMessage());
    }

    // ---- access at the snapshot (A-15), and feeds ----

    @Test
    void aRevokeAppliesToTransactionsBegunAfterIt() {
        String r = role(Set.of(Need.of(Action.SELECT, "memo")));
        Engine as = as(r);
        try (Txn before = as.begin(TxnOptions.snapshot())) {
            // Read once first: a client describes a table as its session sees it now, not as of the snapshot.
            assertTrue(before.get("memo", memo).isPresent());
            ok(new SecurityChange.RemoveGrant(Grant.on(r, Action.SELECT, "memo")));
            assertTrue(before.get("memo", memo).isPresent(), "a transaction keeps the access it began with");
            try (Txn after = as.begin(TxnOptions.snapshot())) {
                assertThrows(EngineException.class, () -> after.get("memo", memo));
            }
        }
    }

    @Test
    void aFeedNeedsSelectOnEveryColumn() {
        FeedOptions memos = new FeedOptions(Set.of("memo"), null, false);
        assertThrows(EngineException.class, () -> as(role(Set.of())).feed(memos));
        assertThrows(AccessDenied.class, () -> as(role(Set.of(Need.of(Action.SELECT, "memo", "title"))))
                .feed(memos));
        assertDoesNotThrow(() -> as(role(Set.of(Need.of(Action.SELECT, "memo")))).feed(memos).close());
    }

    @Test
    void aRoleThatDoesNotExistBeginsNothing() {
        ShardEngine in = Hosts.inProcess(owner);
        assertEquals("no role nobody", assertThrows(EngineException.class, () -> in.as("nobody")).getMessage());
    }
}
