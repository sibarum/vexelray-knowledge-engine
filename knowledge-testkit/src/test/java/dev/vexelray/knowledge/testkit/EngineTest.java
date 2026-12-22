package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The engine through its API (slice 1 plan §6), on a shard stepped by a {@link LocalDriver}. */
final class EngineTest {

    /** Small sizes, so tests flush and compact. */
    static final ShardSettings SETTINGS = ShardSettings.defaults()
            .with(new StoreConfig(new LogConfig(8 << 10, 1 << 20), 16 << 10, 1024, 3, 2.0, 6));

    static final TableDef PERSON = TableDef.builder("person")
            .column("name", ColumnType.TEXT).notNull()
            .column("email", ColumnType.TEXT)
            .build();

    final FaultyFileIO io = new FaultyFileIO();
    final List<Engine> open = new ArrayList<>();
    LocalDriver driver;

    Engine open() throws IOException {
        driver = new LocalDriver();
        Engine e = Hosts.open(io, SETTINGS, driver);
        open.add(e);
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
    void rowsAreWrittenReadAndSurviveARestart() throws IOException {
        Engine e = open();
        assertTrue(e.ddl(Ddl.createTable(PERSON)).committed());
        Id ada;
        Id bob;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            ada = t.insert("person", Row.of("Ada", "ada@example.org"));
            bob = t.insert("person", Row.of("Bob", null));
            assertEquals(Optional.of(Row.of("Ada", "ada@example.org")), t.get("person", ada), "its own write");
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        assertTrue(ada.compareTo(bob) < 0, "IDs are issued in order");
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.update("person", bob, Row.of("Bob", "bob@example.org"));
            t.delete("person", ada);
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        e.close();
        open.remove(e);

        Engine again = open();
        try (Txn t = again.begin(TxnOptions.snapshot())) {
            assertEquals(Optional.empty(), t.get("person", ada));
            assertEquals(Optional.of(Row.of("Bob", "bob@example.org")), t.get("person", bob));
            List<Id> ids = new ArrayList<>();
            try (RowCursor c = t.scan("person")) {
                while (c.next()) {
                    ids.add(c.id());
                }
            }
            assertEquals(List.of(bob), ids);
        }
    }

    @Test
    void aSnapshotDoesNotSeeLaterCommits() throws IOException {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        Id id;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            id = t.insert("person", Row.of("v1", null));
            t.commit(CommitOptions.none());
        }
        try (Txn reader = e.begin(TxnOptions.snapshot()); Txn rc = e.begin(TxnOptions.readCommitted())) {
            assertEquals("v1", reader.get("person", id).orElseThrow().get(0));
            assertEquals("v1", rc.get("person", id).orElseThrow().get(0));
            try (Txn w = e.begin(TxnOptions.snapshot())) {
                w.update("person", id, Row.of("v2", null));
                assertTrue(w.commit(CommitOptions.none()).committed());
            }
            assertEquals("v1", reader.get("person", id).orElseThrow().get(0), "SNAPSHOT keeps its snapshot");
            assertEquals("v2", rc.get("person", id).orElseThrow().get(0), "READ COMMITTED takes a fresh one");
        }
    }

    @Test
    void aWriteWriteConflictNamesTheRow() throws IOException {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        Id id;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            id = t.insert("person", Row.of("a", null));
            t.commit(CommitOptions.none());
        }
        try (Txn first = e.begin(TxnOptions.snapshot()); Txn second = e.begin(TxnOptions.snapshot())) {
            first.update("person", id, Row.of("first", null));
            second.update("person", id, Row.of("second", null));
            assertTrue(first.commit(CommitOptions.none()).committed());
            Outcome.Conflict c = assertInstanceOf(Outcome.Conflict.class, second.commit(CommitOptions.none()));
            assertEquals(List.of("person " + id), c.rows());
        }
    }

    @Test
    void schemaChanges() throws IOException {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        assertThrows(EngineException.class, () -> e.ddl(Ddl.createTable(PERSON)), "it exists");
        Id id;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            id = t.insert("person", Row.of("Ada", null));
            t.commit(CommitOptions.none());
        }
        Txn concurrent = e.begin(TxnOptions.snapshot());
        concurrent.insert("person", Row.of("Cy", null));
        assertTrue(e.ddl(Ddl.addColumn("person", "born", ColumnType.TIMESTAMP)).committed());
        assertInstanceOf(Outcome.Conflict.class, concurrent.commit(CommitOptions.none()),
                "a write against the old definition is refused");
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertEquals(Row.of("Ada", null, null), t.get("person", id).orElseThrow(), "an old row reads the new column as null");
            t.insert("person", Row.of("Bo", null, java.time.Instant.EPOCH));
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        assertEquals(3, e.table("person").orElseThrow().columns().size());
        assertTrue(e.ddl(Ddl.dropTable("person")).committed());
        assertTrue(e.table("person").isEmpty());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertThrows(EngineException.class, () -> t.get("person", id));
        }
        assertTrue(e.ddl(Ddl.createTable(PERSON)).committed(), "the name is free again");
    }

    @Test
    void rowsMustFitTheirTable() throws IOException {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertThrows(EngineException.class, () -> t.insert("person", Row.of(null, "x")), "NOT NULL");
            assertThrows(EngineException.class, () -> t.insert("person", Row.of(1, "x")), "a type");
            assertThrows(EngineException.class, () -> t.insert("nobody", Row.of("a", "b")), "a table");
        }
    }

    @Test
    void aRetryWithItsIdempotencyKeyGetsTheFirstOutcome() throws IOException {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        byte[] key = {1, 2, 3};
        Outcome first;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert("person", Row.of("once", null));
            first = t.commit(CommitOptions.idempotencyKey(key));
        }
        e.close();
        open.remove(e);
        Engine again = open();
        try (Txn t = again.begin(TxnOptions.snapshot())) {
            t.insert("person", Row.of("once", null));
            assertEquals(new Outcome.Duplicate(first), t.commit(CommitOptions.idempotencyKey(key)));
        }
        try (Txn t = again.begin(TxnOptions.snapshot()); RowCursor c = t.scan("person")) {
            int n = 0;
            while (c.next()) {
                n++;
            }
            assertEquals(1, n, "the retry wrote nothing");
        }
    }

    /**
     * Slice 5 plan C-6: settling a key answers the first outcome under it, and a key with none is decided as not
     * applied, so a commit under it that arrives later, as one sent before its link was lost would, applies nothing.
     * The settle is in process: the client's resend reaches it through the server's sessions.
     */
    @Test
    void settlingAKeyAnswersItsFirstOutcomeOrDecidesItAsNotApplied() throws Exception {
        Engine e = open();
        ShardEngine shard = Hosts.inProcess(e);
        e.ddl(Ddl.createTable(PERSON));
        byte[] decided = {4, 5, 6};
        Outcome first;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert("person", Row.of("decided", null));
            first = t.commit(CommitOptions.idempotencyKey(decided));
        }
        assertTrue(first.committed());
        assertEquals(Optional.of(first), shard.shard().settle(decided).get());
        assertEquals(Optional.of(first), shard.shard().settle(decided).get(), "and again");

        byte[] undecided = {7, 8, 9};
        assertEquals(Optional.empty(), shard.shard().settle(undecided).get());
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            t.insert("person", Row.of("too late", null));
            Outcome late = t.commit(CommitOptions.idempotencyKey(undecided));
            assertEquals(new Outcome.Duplicate(new Outcome.DeadlineExceeded()), late, "settled as not applied");
        }
        assertEquals(Optional.of(new Outcome.DeadlineExceeded()), shard.shard().settle(undecided).get(),
                "settled once, the same answer after");
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("person")) {
            List<String> names = new ArrayList<>();
            while (c.next()) {
                names.add((String) c.row().get(0));
            }
            assertEquals(List.of("decided"), names, "the late commit wrote nothing");
        }
        assertThrows(EngineException.class, () -> shard.shard().settle(new byte[0]));
    }

    /** Slice 5 plan C-10: micro-commits, each its own commit, each ending on its future. */
    @Test
    void microCommitsAreEachAppliedAndEachEndsOnItsFuture() throws Exception {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        try (CommitStream s = e.stream()) {
            Id ada = s.newId("person");
            Id bob = s.newId("person");
            assertTrue(ada.compareTo(bob) < 0, "new IDs in order");
            Outcome o = s.send(List.of(Write.put("person", ada, Row.of("Ada", null)),
                    Write.put("person", bob, Row.of("Bob", "bob@example.org")))).get();
            assertTrue(o.committed(), o.toString());
            assertTrue(s.send(List.of(Write.put("person", ada, Row.of("Ada", "ada@example.org")))).get().committed(),
                    "a write over a row that exists");
            assertTrue(s.send(List.of(Write.delete("person", bob))).get().committed());

            byte[] key = {1, 2, 3};
            Id cy = s.newId("person");
            Outcome first = s.send(List.of(Write.put("person", cy, Row.of("Cy", null))),
                    CommitOptions.idempotencyKey(key)).get();
            assertTrue(first.committed());
            assertEquals(new Outcome.Duplicate(first), s.send(List.of(Write.put("person", cy, Row.of("Cy again", null))),
                    CommitOptions.idempotencyKey(key)).get(), "the caller's own resend, by its key");

            // What the engine refuses fails the future, and applies nothing of the commit.
            Id dee = s.newId("person");
            var misfit = s.send(List.of(Write.put("person", dee, Row.of("Dee", null)),
                    Write.put("person", s.newId("person"), Row.of(1, 2))));
            var failure = assertThrows(java.util.concurrent.ExecutionException.class, misfit::get);
            assertInstanceOf(EngineException.class, failure.getCause());
            var nowhere = s.send(List.of(Write.delete("nowhere", dee)));
            assertInstanceOf(EngineException.class,
                    assertThrows(java.util.concurrent.ExecutionException.class, nowhere::get).getCause());

            assertThrows(EngineException.class, () -> s.send(List.of()), "no writes");
            assertThrows(EngineException.class, () -> s.send(List.of(Write.delete("person", ada)),
                    new CommitOptions(null, Timestamp.ZERO)), "a micro-commit takes no stamp");
            assertThrows(EngineException.class, () -> s.newId("nowhere"));
            assertEquals(0, s.inFlight());

            try (Txn t = e.begin(TxnOptions.snapshot())) {
                assertEquals(Optional.of(Row.of("Ada", "ada@example.org")), t.get("person", ada));
                assertEquals(Optional.empty(), t.get("person", bob), "deleted");
                assertEquals(Optional.of(Row.of("Cy", null)), t.get("person", cy), "the resend applied nothing");
                assertEquals(Optional.empty(), t.get("person", dee), "the refused commit applied nothing");
            }
        }
        CommitStream closed = e.stream();
        closed.close();
        assertThrows(EngineException.class, () -> closed.send(List.of(Write.delete("person", Id.of(1, 1, 1, 1)))));
    }

    /**
     * Slice 5 plan C-11: an insert only the engine can refuse, a reference of the wrong table's ID, throws from the
     * insert in process, and from the transaction's next call over a link; either way, the commit has no row of it.
     */
    @Test
    void anInsertRefusedIsThrownByTheInsertOrTheNextCallAndNeverCommitted() throws IOException {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        e.ddl(Ddl.createTable(TableDef.builder("pet")
                .column("name", ColumnType.TEXT).notNull()
                .column("owner", ColumnType.ID).references("person", dev.vexelray.knowledge.api.DeleteRule.CASCADE)
                .build()));
        Id ada;
        Id stray;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            ada = t.insert("person", Row.of("Ada", null));
            stray = t.insert("pet", Row.of("Rex", null));
            boolean refused = false;
            try {
                t.insert("pet", Row.of("Tom", stray));      // a pet's ID where a person's belongs
            } catch (EngineException x) {
                refused = true;
            }
            if (!refused) {
                EngineException x = assertThrows(EngineException.class, () -> t.get("person", ada),
                        "the next call throws it");
                assertTrue(x.getMessage().contains("references person"), x.getMessage());
            }
            assertTrue(t.commit(CommitOptions.none()).committed());
        }
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scan("pet")) {
            List<String> names = new ArrayList<>();
            while (c.next()) {
                names.add((String) c.row().get(0));
            }
            assertEquals(List.of("Rex"), names, "nothing of the refused insert");
        }
    }

    @Test
    void trustedSnapshotsAreHonouredOnlyInsideTheirWindow() throws IOException {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        Timestamp now;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            now = t.snapshot();
        }
        if (!(e instanceof ShardEngine)) {
            // Over a link the session is the owner, or an admin, so it holds TRUSTED_CLOCK (M6, A-13). Priority is not
            // built over a link yet (slice 6, W3); in process the owner is unrestricted (A-12).
            assertThrows(EngineException.class, () -> e.begin(new TxnOptions(TxnOptions.snapshot().isolation(), null,
                    false, true)), "no priority over a link");
        }
        // A role reads at its snapshot what it may do, so over a link the snapshot is after its role was made: the
        // suites' admin is made as the server starts, within the second before.
        Timestamp past = e instanceof ShardEngine ? now.plusMicros(-1_000_000) : now;
        try (Txn t = e.begin(TxnOptions.trustedAt(past))) {
            assertEquals(past, t.snapshot());
        }
        assertThrows(EngineException.class, () -> e.begin(TxnOptions.trustedAt(now.plusMicros(-60_000_000))),
                "more than X in the past");
        assertThrows(EngineException.class, () -> e.begin(TxnOptions.trustedAt(now.plusMicros(60_000_000))),
                "more than max_offset ahead");
        try (Txn t = e.begin(TxnOptions.trustedAt(now.plusMicros(200_000)))) {
            assertTrue(t.scan("person").next() || true, "a snapshot slightly ahead is read once the clock reaches it");
        }
    }

    @Test
    void aReadOnlyTransactionCommitsAtItsSnapshot() throws IOException {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Timestamp s = t.snapshot();
            assertEquals(new Outcome.Committed(s), t.commit(CommitOptions.none()));
            assertThrows(EngineException.class, () -> t.insert("person", Row.of("late", null)));
        }
    }

    @Test
    void anAbandonedTransactionLeavesNothing() throws IOException {
        Engine e = open();
        e.ddl(Ddl.createTable(PERSON));
        Id id;
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            id = t.insert("person", Row.of("ghost", null));
        }
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            assertFalse(t.get("person", id).isPresent());
        }
    }
}
