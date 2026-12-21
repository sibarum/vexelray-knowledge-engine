package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Policy;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.query.Physical;
import dev.vexelray.knowledge.query.Planner;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan W3, §1 item 3: the row-security checker. Random policies over random rows, for roles that are members of a
 * group or not; every read a role makes, by get, scan, index scan, query, hop and nearest, is compared with the rows a
 * brute-force oracle lets it see, which evaluates each policy in Java, apart from the engine. Random writes are
 * compared the same way: an insert or an update whose row after fails its {@code CHECK} is refused, an update of a row
 * its {@code USING} hides is refused as not found, and a delete of one changes nothing.
 */
final class RowSecurityTest {

    static final TableDef ITEM = TableDef.builder("item")
            .column("owner", ColumnType.TEXT).notNull()
            .column("team", ColumnType.TEXT)
            .column("n", ColumnType.INT4).notNull()
            .index("item_n", "n")
            .build();
    static final TableDef TAG = TableDef.builder("tag")
            .column("item", ColumnType.ID).notNull().references("item", DeleteRule.CASCADE)
            .column("owner", ColumnType.TEXT).notNull()
            .column("label", ColumnType.TEXT).notNull()
            .build();

    static final List<String> USERS = List.of("alice", "bob", "carol");
    static final String TEAM = "team_a";
    static final List<String> OWNERS = List.of("alice", "bob", "carol", "dave");

    /** A predicate as the engine reads it, and as the oracle does. */
    record Pred(String ir, Oracle java) {
    }

    interface Oracle {
        boolean test(Map<String, Object> row, String role);
    }

    static Set<String> rolesOf(String role) {
        return role.equals("alice") || role.equals("bob") ? Set.of(role, TEAM) : Set.of(role);
    }

    static final Pred BY_OWNER = new Pred("(= owner $session.role)", (r, role) -> role.equals(r.get("owner")));
    static final Pred IN_TEAM = new Pred("$role.team_a", (r, role) -> rolesOf(role).contains(TEAM));
    static final List<Pred> ITEM_PREDS = List.of(BY_OWNER, IN_TEAM,
            new Pred("(< n 50)", (r, role) -> (int) r.get("n") < 50),
            new Pred("(= team \"a\")", (r, role) -> "a".equals(r.get("team"))),
            new Pred("(is-null team)", (r, role) -> r.get("team") == null),
            new Pred("(and (>= n 20) (not (= owner $session.role)))",
                    (r, role) -> (int) r.get("n") >= 20 && !role.equals(r.get("owner"))));
    static final List<Pred> TAG_PREDS = List.of(BY_OWNER, IN_TEAM,
            new Pred("(starts-with label \"x\")", (r, role) -> ((String) r.get("label")).startsWith("x")));

    /** A policy in force, for the oracle. */
    record Rule(Action action, Pred pred, String to) {
        boolean applies(String role) {
            return to == null || rolesOf(role).contains(to);
        }
    }

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine engine;
    ShardEngine owner;
    Security security;

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        engine = Hosts.open(io, EngineTest.SETTINGS, driver);
        owner = Hosts.inProcess(engine);
        security = owner.security();
        ok(new SecurityChange.CreateRole(Role.group(TEAM)));
        for (String u : USERS) {
            ok(new SecurityChange.CreateRole(Role.user(u)));
        }
        ok(new SecurityChange.AddMember("alice", TEAM));
        ok(new SecurityChange.AddMember("bob", TEAM));
    }

    @AfterEach
    void close() {
        engine.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    void ok(SecurityChange change) {
        assertTrue(security.change(change).committed(), change.toString());
    }

    void grantAll(String table) {
        for (String u : USERS) {
            for (Action a : Action.values()) {
                ok(new SecurityChange.AddGrant(Grant.on(u, a, table)));
            }
        }
    }

    /** Row security on {@code table}, perhaps, with up to two random {@code SELECT} policies; what the oracle needs. */
    List<Rule> randomPolicies(Random rnd, String table, List<Pred> pool, int seed) {
        List<Rule> rules = new ArrayList<>();
        if (rnd.nextInt(5) == 0) {
            return null;                                    // row security off: every row
        }
        ok(new SecurityChange.SetRowSecurity(table, true));
        int count = rnd.nextInt(3);
        for (int i = 0; i < count; i++) {
            Pred p = pool.get(rnd.nextInt(pool.size()));
            List<String> targets = List.of("alice", "bob", "carol", TEAM);
            String to = rnd.nextBoolean() ? null : targets.get(rnd.nextInt(targets.size()));
            Policy policy = Policy.of(table, "p" + seed + "_" + i, Action.SELECT, p.ir(), null);
            ok(new SecurityChange.CreatePolicy(to == null ? policy : policy.to(to)));
            rules.add(new Rule(Action.SELECT, p, to));
        }
        return rules;
    }

    static boolean sees(List<Rule> rules, Action action, Map<String, Object> row, String role) {
        if (rules == null) {
            return true;
        }
        for (Rule r : rules) {
            if (r.action() == action && r.applies(role) && r.pred().java().test(row, role)) {
                return true;
            }
        }
        return false;
    }

    static Map<String, Object> item(Row r) {
        Map<String, Object> m = new HashMap<>();
        m.put("owner", r.get(0));
        m.put("team", r.get(1));
        m.put("n", r.get(2));
        return m;
    }

    static Map<String, Object> tag(Row r) {
        Map<String, Object> m = new HashMap<>();
        m.put("item", r.get(0));
        m.put("owner", r.get(1));
        m.put("label", r.get(2));
        return m;
    }

    static Set<Id> ids(RowCursor c) {
        Set<Id> out = new TreeSet<>(Comparator.comparing(Id::toString));
        while (c.next()) {
            out.add(c.id());
        }
        c.close();
        return out;
    }

    static Set<String> cells(QueryResult q) {
        Set<String> out = new TreeSet<>();
        for (Row r : q.rows()) {
            List<String> cells = new ArrayList<>();
            for (int i = 0; i < r.size(); i++) {
                cells.add(String.valueOf(r.get(i)));
            }
            out.add(String.join(" ", cells));
        }
        return out;
    }

    static Set<Id> sorted(java.util.Collection<Id> ids) {
        Set<Id> out = new TreeSet<>(Comparator.comparing(Id::toString));
        out.addAll(ids);
        return out;
    }

    @Test
    void everyReadEqualsTheRowsTheRolesPoliciesLetItSee() {
        assertTrue(owner.ddl(Ddl.createTable(ITEM)).committed());
        assertTrue(owner.ddl(Ddl.createTable(TAG)).committed());
        assertTrue(owner.ddl(Ddl.createGraph(new GraphDef("g", List.of("item", "tag"),
                List.of(GraphDef.Label.reference("tag", "item"))))).committed());
        grantAll("item");
        grantAll("tag");
        for (int seed = 0; seed < 25; seed++) {
            Random rnd = new Random(seed);
            // Fresh rows and policies each round: the previous round's are dropped first.
            for (Policy p : security.policies("item")) {
                ok(new SecurityChange.DropPolicy("item", p.name()));
            }
            for (Policy p : security.policies("tag")) {
                ok(new SecurityChange.DropPolicy("tag", p.name()));
            }
            ok(new SecurityChange.SetRowSecurity("item", false));
            ok(new SecurityChange.SetRowSecurity("tag", false));
            Map<Id, Map<String, Object>> items = new LinkedHashMap<>();
            Map<Id, Map<String, Object>> tags = new LinkedHashMap<>();
            assertTrue(EntityTest.commit(owner, t -> {
                drain(t, "tag");
                drain(t, "item");
                for (int i = 0; i < 40; i++) {
                    String team = switch (rnd.nextInt(3)) {
                        case 0 -> "a";
                        case 1 -> "b";
                        default -> null;
                    };
                    Row r = Row.of(OWNERS.get(rnd.nextInt(OWNERS.size())), team, rnd.nextInt(100));
                    items.put(t.insert("item", r), item(r));
                }
                List<Id> all = new ArrayList<>(items.keySet());
                for (int i = 0; i < 30; i++) {
                    Row r = Row.of(all.get(rnd.nextInt(all.size())), OWNERS.get(rnd.nextInt(OWNERS.size())),
                            (rnd.nextBoolean() ? "x" : "y") + i);
                    tags.put(t.insert("tag", r), tag(r));
                }
            }).committed());
            List<Rule> itemRules = randomPolicies(rnd, "item", ITEM_PREDS, seed);
            List<Rule> tagRules = randomPolicies(rnd, "tag", TAG_PREDS, seed);
            String where = "seed " + seed + ", item " + itemRules + ", tag " + tagRules;
            for (String role : USERS) {
                Set<Id> seenItems = new HashSet<>();
                items.forEach((id, r) -> {
                    if (sees(itemRules, Action.SELECT, r, role)) {
                        seenItems.add(id);
                    }
                });
                Set<Id> seenTags = new HashSet<>();
                tags.forEach((id, r) -> {
                    if (sees(tagRules, Action.SELECT, r, role)) {
                        seenTags.add(id);
                    }
                });
                String as = where + ", as " + role;
                try (Txn t = owner.as(role).begin(TxnOptions.snapshot())) {
                    assertEquals(sorted(seenItems), ids(t.scan("item")), "scan, " + as);
                    for (Id id : items.keySet()) {
                        assertEquals(seenItems.contains(id), t.get("item", id).isPresent(), "get, " + as);
                    }
                    Set<Id> ranged = new HashSet<>();
                    for (Id id : seenItems) {
                        int n = (int) items.get(id).get("n");
                        if (n >= 20 && n < 60) {
                            ranged.add(id);
                        }
                    }
                    assertEquals(sorted(ranged), ids(t.scanIndex("item_n", KeyRange.between(List.of(20), List.of(60)))),
                            "scanIndex, " + as);
                    Set<String> low = new TreeSet<>();
                    for (Id id : seenItems) {
                        if ((int) items.get(id).get("n") < 30) {
                            low.add(id.toString());
                        }
                    }
                    assertEquals(low, cells(t.query(IrText.parseRel(
                            "(project (filter (scan item i) (< i.n 30)) out (id i.id))"))), "query, " + as);
                    Set<String> hops = new TreeSet<>();
                    for (Id tid : seenTags) {
                        Id iid = (Id) tags.get(tid).get("item");
                        if (seenItems.contains(iid)) {
                            hops.add(tid + " " + iid);
                        }
                    }
                    assertEquals(hops, cells(t.query(IrText.parseRel(
                            "(project (expand (scan tag t) t g (tag.item) out - i inner) out (t t.id) (i i.id))"))),
                            "hop, " + as);
                    assertEquals(hops, cells(t.query(IrText.parseRel(
                            "(project (follow (scan tag t) t item i inner) out (t t.id) (i i.id))"))), "follow, " + as);
                }
            }
            // The owner of the tables, and ADMIN, bypass: $owner sees every row.
            try (Txn t = owner.begin(TxnOptions.snapshot())) {
                assertEquals(sorted(items.keySet()), ids(t.scan("item")), where);
            }
        }
    }

    static void drain(Txn t, String table) {
        try (RowCursor c = t.scan(table)) {
            List<Id> ids = new ArrayList<>();
            while (c.next()) {
                ids.add(c.id());
            }
            ids.forEach(id -> t.delete(table, id));
        }
    }

    @Test
    void writesAreCheckedBeforeAndAfter() {
        assertTrue(owner.ddl(Ddl.createTable(ITEM)).committed());
        grantAll("item");
        ok(new SecurityChange.SetRowSecurity("item", true));
        ok(new SecurityChange.CreatePolicy(Policy.of("item", "read", Action.SELECT, "(or (= owner $session.role) $role.team_a)", null)));
        ok(new SecurityChange.CreatePolicy(Policy.of("item", "add", Action.INSERT, null, "(= owner $session.role)")));
        ok(new SecurityChange.CreatePolicy(Policy.of("item", "change", Action.UPDATE, "(= owner $session.role)",
                "(< n 50)")));
        ok(new SecurityChange.CreatePolicy(Policy.of("item", "remove", Action.DELETE, "(>= n 10)", null)));
        Pred read = new Pred("", (r, role) -> role.equals(r.get("owner")) || rolesOf(role).contains(TEAM));
        Pred add = BY_OWNER;
        Pred changeUsing = BY_OWNER;
        Pred changeCheck = new Pred("", (r, role) -> (int) r.get("n") < 50);
        Pred remove = new Pred("", (r, role) -> (int) r.get("n") >= 10);

        Map<Id, Map<String, Object>> rows = new LinkedHashMap<>();
        Random rnd = new Random(7);
        int refusedChecks = 0;
        int hiddenUpdates = 0;
        int hiddenDeletes = 0;
        for (int step = 0; step < 300; step++) {
            String role = USERS.get(rnd.nextInt(USERS.size()));
            Row r = Row.of(OWNERS.get(rnd.nextInt(OWNERS.size())), null, rnd.nextInt(100));
            List<Id> existing = new ArrayList<>(rows.keySet());
            int op = existing.isEmpty() ? 0 : rnd.nextInt(3);
            String at = "step " + step + " as " + role;
            try (Txn t = owner.as(role).begin(TxnOptions.snapshot())) {
                if (op == 0) {
                    if (add.java().test(item(r), role)) {
                        Id id = t.insert("item", r);
                        assertTrue(t.commit(CommitOptions.none()).committed(), at);
                        rows.put(id, item(r));
                    } else {
                        assertThrows(AccessDenied.class, () -> t.insert("item", r), at);
                        refusedChecks++;
                    }
                } else if (op == 1) {
                    Id id = existing.get(rnd.nextInt(existing.size()));
                    if (!changeUsing.java().test(rows.get(id), role)) {
                        EngineException e = assertThrows(EngineException.class, () -> t.update("item", id, r), at);
                        assertEquals("item " + id + " does not exist", e.getMessage(), at);
                        hiddenUpdates++;
                    } else if (!changeCheck.java().test(item(r), role)) {
                        assertThrows(AccessDenied.class, () -> t.update("item", id, r), at);
                        refusedChecks++;
                    } else {
                        t.update("item", id, r);
                        assertTrue(t.commit(CommitOptions.none()).committed(), at);
                        rows.put(id, item(r));
                    }
                } else {
                    Id id = existing.get(rnd.nextInt(existing.size()));
                    t.delete("item", id);
                    assertTrue(t.commit(CommitOptions.none()).committed(), at);
                    if (remove.java().test(rows.get(id), role)) {
                        rows.remove(id);
                    } else {
                        hiddenDeletes++;
                    }
                }
            }
            try (Txn t = owner.begin(TxnOptions.snapshot())) {
                assertEquals(sorted(rows.keySet()), ids(t.scan("item")), "the store after " + at);
            }
            for (String u : USERS) {
                Set<Id> seen = new HashSet<>();
                rows.forEach((id, row) -> {
                    if (read.java().test(row, u)) {
                        seen.add(id);
                    }
                });
                try (Txn t = owner.as(u).begin(TxnOptions.snapshot())) {
                    assertEquals(sorted(seen), ids(t.scan("item")), "what " + u + " sees after " + at);
                }
            }
        }
        assertTrue(refusedChecks > 10 && hiddenUpdates > 10 && hiddenDeletes > 5,
                refusedChecks + " " + hiddenUpdates + " " + hiddenDeletes);
    }

    // ---- vectors ----

    /** Picks a nearest's path of class {@code path} where one is offered, and otherwise the cheapest. */
    static Planner.Chooser preferring(Class<? extends Physical.Path> path) {
        return candidates -> {
            for (int i = 0; i < candidates.size(); i++) {
                if (path.isInstance(candidates.get(i).path())) {
                    return i;
                }
            }
            return Planner.Chooser.CHEAPEST.choose(candidates);
        };
    }

    static double cosine(float[] a, float[] b) {
        double dot = 0;
        double na = 0;
        double nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        return dot / Math.sqrt(na * nb);
    }

    @Test
    void aNearestFindsKAmongTheVisibleRowsByEveryPath() {
        assertTrue(owner.register(KbSchema.INSTANCE).committed());
        String chunk = Chunk_.TYPE.table().name();
        for (String u : USERS) {
            ok(new SecurityChange.AddGrant(Grant.on(u, Action.SELECT, chunk)));
        }
        ok(new SecurityChange.SetRowSecurity(chunk, true));
        ok(new SecurityChange.CreatePolicy(Policy.of(chunk, "early", Action.SELECT, "(< seq 8)", null)));
        Random rnd = new Random(3);
        Map<Id, float[]> visible = new HashMap<>();
        assertTrue(EntityTest.commit(owner, t -> {
            Ref<Doc> d = t.newRef(Doc_.TYPE);
            t.put(new Doc(d, "doc", null));
            for (int seq = 0; seq < 200; seq++) {
                Ref<Chunk> c = t.newRef(Chunk_.TYPE);
                t.put(new Chunk(c, d, "c" + seq, seq));
                float[] v = {rnd.nextFloat() - 0.5f, rnd.nextFloat() - 0.5f, rnd.nextFloat() - 0.5f,
                        rnd.nextFloat() - 0.5f};
                t.embed(DocV1_.SPACE, c, Vec.float32(v), null);
                if (seq < 8) {
                    visible.put(c.id(), v);
                }
            }
        }).committed());
        float[] q = {1, 0, 0, 0};
        List<Id> best = new ArrayList<>(visible.keySet());
        best.sort(Comparator.comparingDouble((Id id) -> -cosine(visible.get(id), q)));
        Set<String> top = new TreeSet<>();
        best.subList(0, 5).forEach(id -> top.add(id.toString()));
        String rel = "(project (nearest (scan " + chunk + " c) c doc@v1 cosine " + VectorQueryTest.QV
                + " 5 -) out (id c.id))";
        for (Class<? extends Physical.Path> path : List.of(Physical.FlatSpace.class, Physical.IndexSearch.class,
                Physical.FlatInput.class)) {
            try (Txn t = owner.as("carol").begin(TxnOptions.snapshot(), preferring(path))) {
                String plan = t.explain(IrText.parseRel(rel)).toString();
                Set<String> got = cells(t.query(IrText.parseRel(rel)));
                assertEquals(top, got, path.getSimpleName() + ": " + plan);
            }
        }
    }

    /**
     * W3's deferral, run in W6: HNSW's recall against brute force over the visible rows, by selectivity, at 2,000
     * chunks. A policy leaves half, a tenth or a hundredth visible; each of 20 queries on the index's path finds k = 10
     * rows, and together at least 95% of the true top 10 (slice 4's bar, as {@code VectorFuzzTest} holds it).
     */
    @Test
    void hnswRecallUnderAPolicyHoldsAtEachSelectivity() {
        assertTrue(owner.register(KbSchema.INSTANCE).committed());
        String chunk = Chunk_.TYPE.table().name();
        ok(new SecurityChange.AddGrant(Grant.on("carol", Action.SELECT, chunk)));
        ok(new SecurityChange.SetRowSecurity(chunk, true));
        int n = 2_000;
        Random rnd = new Random(11);
        Map<Id, float[]> vectors = new HashMap<>();
        Map<Id, Integer> seqs = new HashMap<>();
        assertTrue(EntityTest.commit(owner, t -> {
            Ref<Doc> d = t.newRef(Doc_.TYPE);
            t.put(new Doc(d, "doc", null));
            for (int seq = 0; seq < n; seq++) {
                Ref<Chunk> c = t.newRef(Chunk_.TYPE);
                t.put(new Chunk(c, d, "c" + seq, seq));
                float[] v = {rnd.nextFloat() - 0.5f, rnd.nextFloat() - 0.5f, rnd.nextFloat() - 0.5f,
                        rnd.nextFloat() - 0.5f};
                t.embed(DocV1_.SPACE, c, Vec.float32(v), null);
                vectors.put(c.id(), v);
                seqs.put(c.id(), seq);
            }
        }).committed());
        StringBuilder report = new StringBuilder();
        String policy = null;
        for (int visible : new int[]{n / 2, n / 10, n / 100}) {
            if (policy != null) {
                ok(new SecurityChange.DropPolicy(chunk, policy));
            }
            policy = "first_" + visible;
            ok(new SecurityChange.CreatePolicy(Policy.of(chunk, policy, Action.SELECT, "(< seq " + visible + ")",
                    null)));
            long wanted = 0;
            long found = 0;
            for (int q = 0; q < 20; q++) {
                float[] query = {rnd.nextFloat() - 0.5f, rnd.nextFloat() - 0.5f, rnd.nextFloat() - 0.5f,
                        rnd.nextFloat() - 0.5f};
                List<Id> best = new ArrayList<>();
                for (Id id : vectors.keySet()) {
                    if (seqs.get(id) < visible) {
                        best.add(id);
                    }
                }
                best.sort(Comparator.comparingDouble((Id id) -> -cosine(vectors.get(id), query)));
                Set<String> top = new TreeSet<>();
                best.subList(0, 10).forEach(id -> top.add(id.toString()));
                String rel = "(project (nearest (scan " + chunk + " c) c doc@v1 cosine " + literal(query)
                        + " 10 -) out (id c.id))";
                try (Txn t = owner.as("carol").begin(TxnOptions.snapshot(), preferring(Physical.IndexSearch.class))) {
                    String plan = t.explain(IrText.parseRel(rel)).toString();
                    assertTrue(plan.contains("by hnsw"), "the index's path: " + plan);
                    Set<String> got = cells(t.query(IrText.parseRel(rel)));
                    assertEquals(10, got.size(), "k rows where k are visible: " + plan);
                    assertTrue(got.stream().allMatch(id -> seqOf(id, seqs) < visible), "only visible rows: " + got);
                    wanted += top.size();
                    found += got.stream().filter(top::contains).count();
                }
            }
            report.append(visible).append(" visible: ").append(found).append(" of ").append(wanted).append("; ");
            assertTrue(found >= 0.95 * wanted, "HNSW recall with " + visible + " of " + n + " visible: " + found
                    + " of " + wanted);
        }
        System.out.println("[row security] HNSW recall by selectivity: " + report);
    }

    private static int seqOf(String id, Map<Id, Integer> seqs) {
        for (Map.Entry<Id, Integer> e : seqs.entrySet()) {
            if (e.getKey().toString().equals(id)) {
                return e.getValue();
            }
        }
        return Integer.MAX_VALUE;
    }

    /** A query vector as the plan IR writes one: float32, little-endian, in base64. */
    static String literal(float[] v) {
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(v.length * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        for (float f : v) {
            b.putFloat(f);
        }
        return "(vec float32 " + v.length + " \"" + java.util.Base64.getEncoder().encodeToString(b.array()) + "\")";
    }

    @Test
    void anOutcomeIsNotChangedForTheOwner() {
        assertTrue(owner.ddl(Ddl.createTable(ITEM)).committed());
        ok(new SecurityChange.SetRowSecurity("item", true));
        Outcome o = EntityTest.commit(owner, t -> t.insert("item", Row.of("x", null, 1)));
        assertTrue(o.committed(), "the owner bypasses: no policy is no obstacle to it");
    }
}
