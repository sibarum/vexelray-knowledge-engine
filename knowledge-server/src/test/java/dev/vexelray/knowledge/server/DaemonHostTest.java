package dev.vexelray.knowledge.server;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.shard.ManualDriver;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.Hosts;
import dev.vexelray.knowledge.txn.ShardSettings;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice R plan W3: the testkit's suites, run in this module, open their shard on daemons. The host is the one
 * registered here, and an engine opened through it commits with a driver that nobody steps: only the daemons can have
 * sequenced the commit. Closing it and opening the same files again recovers what was committed.
 */
final class DaemonHostTest {

    static final TableDef ITEM = TableDef.builder("item").column("name", ColumnType.TEXT).notNull().build();

    @Test
    void theSuitesHereOpenTheirShardOnDaemons() throws Exception {
        assertEquals("DaemonHost", Hosts.name());
        FaultyFileIO io = new FaultyFileIO();
        try (ShardEngine e = Hosts.open(io, ShardSettings.defaults(), new ManualDriver())) {
            assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
            try (Txn t = e.begin(TxnOptions.snapshot())) {
                t.insert("item", Row.of("one"));
                assertTrue(t.commit(CommitOptions.none()).committed(), "sequenced by the daemon, not the driver");
            }
        }
        try (ShardEngine e = Hosts.open(io, ShardSettings.defaults(), new ManualDriver());
             Txn t = e.begin(TxnOptions.snapshot());
             var rows = t.scan("item")) {
            assertTrue(rows.next(), "recovered after the runtime closed the shard");
        }
    }
}
