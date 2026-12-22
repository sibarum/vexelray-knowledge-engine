package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 6 plan §6.11: once data is flushed, committing reads no segment for the catalog, for what a role may do or for
 * validation; and the schema and grants found without reading their rows are those of the snapshot.
 */
final class FlushedReadsTest {

    static final TableDef NOTE = TableDef.builder("note").column("text", ColumnType.TEXT).notNull().build();
    static final TableDef OTHER = TableDef.builder("other").column("text", ColumnType.TEXT).build();

    final FaultyFileIO io = new FaultyFileIO();
    final AtomicReference<Throwable> failure = new AtomicReference<>();
    Shard shard;
    Thread driver;
    volatile boolean stop;

    /** Opens the shard and drives its steps, but not the compactor's, which reads segments to prune the audit. */
    void open() throws Exception {
        stop = false;
        shard = Shard.open(io, ShardSettings.defaults());
        driver = Thread.ofPlatform().daemon().start(() -> {
            try {
                while (!stop) {
                    boolean worked = false;
                    for (Step s : shard.steps()) {
                        if (s.name().equals(Step.COMPACTOR)) {
                            continue;
                        }
                        worked |= s.step();
                    }
                    if (!worked) {
                        Thread.sleep(0, 100_000);
                    }
                }
            } catch (Throwable t) {
                failure.set(t);
            }
        });
    }

    @AfterEach
    void close() throws Exception {
        stop = true;
        driver.join();
        shard.close();
        assertNull(failure.get());
    }

    void flush() throws Exception {
        shard.store.freeze();
        for (int i = 0; i < 10_000 && shard.store.frozenCount() > 0; i++) {
            Thread.sleep(1);
        }
        assertEquals(0, shard.store.frozenCount());
    }

    static void ok(Outcome o) {
        assertTrue(o.committed(), o::toString);
    }

    Id insert(String text) {
        try (Txn t = shard.begin(TxnOptions.snapshot(), "ada")) {
            Id id = t.insert("note", Row.of(text));
            ok(t.commit(CommitOptions.none()));
            return id;
        }
    }

    void setUp() throws Exception {
        open();
        ok(shard.ddl(Ddl.createTable(NOTE)));
        ok(shard.secure(new SecurityChange.CreateRole(Role.user("ada")), Role.OWNER));
        ok(shard.secure(new SecurityChange.AddGrant(Grant.on("ada", Action.INSERT, "note")), Role.OWNER));
    }

    @Test
    void committingAsARoleReadsNoSegment() throws Exception {
        setUp();
        insert("first");
        flush();
        for (boolean reopened : new boolean[] {false, true}) {
            if (reopened) {
                close();
                open();
            }
            assertTrue(shard.store.segmentCount() > 0);
            insert("reads the catalog once, perhaps");
            long before = shard.store.blocksRead();
            for (int i = 0; i < 100; i++) {
                insert("note " + i);
                assertSame(shard.security(), shard.security());
            }
            assertEquals(before, shard.store.blocksRead(), "blocks read by 100 commits, reopened " + reopened);
        }
    }

    @Test
    void aSnapshotKeepsItsSchemaAndGrantsThroughChangesAndFlushes() throws Exception {
        setUp();
        flush();
        Timestamp a = shard.hlc.now();
        ok(shard.ddl(Ddl.createTable(OTHER)));
        ok(shard.secure(new SecurityChange.CreateRole(Role.user("bob")), Role.OWNER));
        flush();
        Timestamp b = shard.hlc.now();
        ok(shard.ddl(Ddl.dropTable("other")));
        flush();
        Timestamp c = shard.hlc.now();
        for (int i = 0; i < 20; i++) {              // enough changes that no decoded state above is still kept
            ok(shard.ddl(Ddl.createTable(OTHER)));
            ok(shard.ddl(Ddl.dropTable("other")));
            ok(shard.secure(new SecurityChange.CreateRole(Role.user("carol" + i)), Role.OWNER));
        }
        ok(shard.ddl(Ddl.createTable(OTHER)));
        ok(shard.secure(new SecurityChange.DropRole("bob"), Role.OWNER));
        flush();
        for (boolean reopened : new boolean[] {false, true}) {
            if (reopened) {
                close();
                open();
            }
            assertFalse(shard.schema(a).table("other").isPresent());
            assertTrue(shard.schema(b).table("other").isPresent());
            assertFalse(shard.schema(c).table("other").isPresent());
            assertFalse(shard.security(a).exists("bob"));
            assertTrue(shard.security(b).exists("bob"));
            assertTrue(shard.security(c).exists("bob"));
        }
    }
}
