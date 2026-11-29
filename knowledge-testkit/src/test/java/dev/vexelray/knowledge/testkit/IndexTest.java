package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slice 1 plan §8.1 and §7.6: secondary indexes through the engine, and unique constraints. */
final class IndexTest {

    static final TableDef PERSON = TableDef.builder("person")
            .column("name", ColumnType.TEXT).notNull()
            .column("email", ColumnType.TEXT)
            .column("age", ColumnType.INT4)
            .uniqueIndex("person_email", "email")
            .index("person_age_name", "age", "name")
            .build();

    final FaultyFileIO io = new FaultyFileIO();
    final List<ShardEngine> open = new ArrayList<>();
    LocalDriver driver;

    ShardEngine open() throws IOException {
        driver = new LocalDriver();
        ShardEngine e = ShardEngine.open(io, EngineTest.SETTINGS, driver);
        open.add(e);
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

    static List<Id> ids(Txn t, String index, KeyRange range) {
        List<Id> out = new ArrayList<>();
        try (RowCursor c = t.scanIndex(index, range)) {
            while (c.next()) {
                out.add(c.id());
            }
        }
        return out;
    }

    static Outcome commit(ShardEngine e, java.util.function.Consumer<Txn> body) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            body.accept(t);
            return t.commit(CommitOptions.none());
        }
    }

    @Test
    void scansFollowInsertsUpdatesAndDeletes() throws IOException {
        ShardEngine e = open();
        e.ddl(Ddl.createTable(PERSON));
        Id[] p = new Id[4];
        assertTrue(commit(e, t -> {
            p[0] = t.insert("person", Row.of("ada", "ada@x", 36));
            p[1] = t.insert("person", Row.of("bob", "bob@x", 20));
            p[2] = t.insert("person", Row.of("abe", null, 36));
            p[3] = t.insert("person", Row.of("cy", "ab@y", null));
        }).committed());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(List.of(p[3], p[0]), ids(t, "person_email", KeyRange.prefix("a")), "by email, NULL email absent");
            assertEquals(List.of(p[2], p[0]), ids(t, "person_age_name", KeyRange.equal(36)), "equal age, then name order");
            assertEquals(List.of(p[0]), ids(t, "person_age_name", KeyRange.equal(36, "ada")));
            assertEquals(List.of(p[3], p[1]), ids(t, "person_age_name", KeyRange.between(List.of(), List.of(36))),
                    "NULL first, then below 36");
            assertEquals(4, ids(t, "person_age_name", KeyRange.all()).size());
            assertEquals(Row.of("ada", "ada@x", 36), firstRow(t, "person_email", KeyRange.equal("ada@x")));
        }
        assertTrue(commit(e, t -> {
            t.update("person", p[0], Row.of("ada", "ada@z", 37));
            t.delete("person", p[1]);
            assertEquals(List.of(p[0]), ids(t, "person_email", KeyRange.equal("ada@z")), "its own update, in a scan");
            assertEquals(List.of(), ids(t, "person_email", KeyRange.equal("ada@x")), "and the old entry gone");
            assertEquals(List.of(), ids(t, "person_email", KeyRange.equal("bob@x")), "its own delete");
        }).committed());
        e.close();
        open.remove(e);
        ShardEngine again = open();
        try (Txn t = again.begin(TxnOptions.snapshot())) {
            assertEquals(List.of(p[0]), ids(t, "person_age_name", KeyRange.equal(37)));
            assertEquals(List.of(p[2]), ids(t, "person_age_name", KeyRange.equal(36)));
            assertEquals(List.of(), ids(t, "person_email", KeyRange.prefix("b")));
        }
    }

    static Row firstRow(Txn t, String index, KeyRange range) {
        try (RowCursor c = t.scanIndex(index, range)) {
            assertTrue(c.next());
            return c.row();
        }
    }

    @Test
    void aSnapshotScansTheIndexAsItWas() throws IOException {
        ShardEngine e = open();
        e.ddl(Ddl.createTable(PERSON));
        Id[] id = new Id[1];
        commit(e, t -> id[0] = t.insert("person", Row.of("ada", "old@x", 1)));
        try (Txn reader = e.begin(TxnOptions.snapshot())) {
            assertTrue(commit(e, t -> t.update("person", id[0], Row.of("ada", "new@x", 1))).committed());
            assertEquals(List.of(id[0]), ids(reader, "person_email", KeyRange.equal("old@x")));
            assertEquals(List.of(), ids(reader, "person_email", KeyRange.equal("new@x")));
        }
    }

    @Test
    void aUniqueIndexRefusesADuplicate() throws IOException {
        ShardEngine e = open();
        e.ddl(Ddl.createTable(PERSON));
        Id[] a = new Id[1];
        assertTrue(commit(e, t -> a[0] = t.insert("person", Row.of("a", "x@x", 1))).committed());
        Outcome dup = commit(e, t -> t.insert("person", Row.of("b", "x@x", 2)));
        Outcome.ConstraintViolated v = assertInstanceOf(Outcome.ConstraintViolated.class, dup);
        assertTrue(v.constraint().contains("person_email"), v.constraint());

        assertTrue(commit(e, t -> t.insert("person", Row.of("c", null, 3))).committed(), "NULLs are not equal");
        assertTrue(commit(e, t -> t.insert("person", Row.of("d", null, 4))).committed());
        assertTrue(commit(e, t -> t.update("person", a[0], Row.of("a2", "x@x", 9))).committed(), "keeping its own value");

        Id[] b = new Id[1];
        assertTrue(commit(e, t -> b[0] = t.insert("person", Row.of("b", "y@x", 2))).committed());
        assertTrue(commit(e, t -> {
            t.update("person", a[0], Row.of("a", "y@x", 1));
            t.update("person", b[0], Row.of("b", "x@x", 2));
        }).committed(), "two rows swap their values in one transaction");
        assertTrue(commit(e, t -> t.delete("person", a[0])).committed());
        assertTrue(commit(e, t -> t.insert("person", Row.of("e", "y@x", 5))).committed(), "a freed value is free");
        assertInstanceOf(Outcome.ConstraintViolated.class,
                commit(e, t -> t.insert("person", Row.of("f", "x@x", 6))), "b still holds x@x");
    }

    /** Concurrent inserts of one value, in one batch or in batches in flight: exactly one commits. */
    @Test
    void ofConcurrentDuplicatesExactlyOneCommits() throws Exception {
        ShardEngine e = open();
        e.ddl(Ddl.createTable(PERSON));
        for (int round = 0; round < 20; round++) {
            String email = "same" + round + "@x";
            List<CompletableFuture<Outcome>> outcomes = new ArrayList<>();
            List<Txn> txns = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                Txn t = e.begin(TxnOptions.snapshot());
                t.insert("person", Row.of("p" + i, email, i));
                txns.add(t);
            }
            for (Txn t : txns) {
                outcomes.add(t.commitAsync(CommitOptions.none()));
            }
            int committed = 0;
            for (CompletableFuture<Outcome> f : outcomes) {
                Outcome o = f.get();
                if (o.committed()) {
                    committed++;
                } else {
                    assertInstanceOf(Outcome.ConstraintViolated.class, o);
                }
            }
            assertEquals(1, committed, "round " + round);
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                assertEquals(1, ids(t, "person_email", KeyRange.equal(email)).size());
            }
        }
    }

    /** After a random workload with flushes, every row is found by its values and nothing else is. */
    @Test
    void theIndexAgreesWithTheRowsAfterARandomWorkload() throws IOException {
        ShardEngine e = open();
        e.ddl(Ddl.createTable(PERSON));
        Random r = new Random(141);
        Map<Id, Row> model = new HashMap<>();
        for (int step = 0; step < 400; step++) {
            List<Id> ids = new ArrayList<>(model.keySet());
            Outcome o;
            Map<Id, Row> changes = new HashMap<>();
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                for (int k = 0; k < 1 + r.nextInt(3); k++) {
                    Row row = Row.of("n" + r.nextInt(5), r.nextInt(3) == 0 ? null : "m" + r.nextInt(400) + "@x",
                            r.nextInt(4) == 0 ? null : r.nextInt(6));
                    int a = r.nextInt(4);
                    if (a == 0 || ids.isEmpty()) {
                        changes.put(t.insert("person", row), row);
                    } else if (a == 1) {
                        Id id = ids.get(r.nextInt(ids.size()));
                        t.delete("person", id);
                        changes.put(id, null);
                    } else {
                        Id id = ids.get(r.nextInt(ids.size()));
                        t.update("person", id, row);
                        changes.put(id, row);
                    }
                }
                o = t.commit(CommitOptions.none());
            }
            if (o.committed()) {
                changes.forEach((id, row) -> {
                    if (row == null) {
                        model.remove(id);
                    } else {
                        model.put(id, row);
                    }
                });
            } else {
                assertInstanceOf(Outcome.ConstraintViolated.class, o, "a lone writer can only collide on email");
            }
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(model.size(), ids(t, "person_age_name", KeyRange.all()).size());
            assertEquals(model.values().stream().filter(row -> row.get(1) != null).count(),
                    ids(t, "person_email", KeyRange.prefix("m")).size());
            for (Map.Entry<Id, Row> m : model.entrySet()) {
                Row row = m.getValue();
                assertTrue(ids(t, "person_age_name", KeyRange.equal(row.get(2), row.get(0))).contains(m.getKey()));
                if (row.get(1) != null) {
                    assertEquals(List.of(m.getKey()), ids(t, "person_email", KeyRange.equal(row.get(1))));
                }
            }
            try (RowCursor c = t.scanIndex("person_age_name", KeyRange.equal(3))) {
                while (c.next()) {
                    assertTrue(Objects.equals(3, c.row().get(2)), "exact: every row has the value scanned for");
                }
            }
        }
    }

    @Test
    void indexNamesAreUniqueAndScansMustFit() throws IOException {
        ShardEngine e = open();
        e.ddl(Ddl.createTable(PERSON));
        TableDef clash = TableDef.builder("other").column("email", ColumnType.TEXT).index("person_email", "email").build();
        assertThrows(EngineException.class, () -> e.ddl(Ddl.createTable(clash)));
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertThrows(EngineException.class, () -> t.scanIndex("nope", KeyRange.all()));
            assertThrows(EngineException.class, () -> t.scanIndex("person_age_name", KeyRange.prefix("a")));
        }
    }
}
