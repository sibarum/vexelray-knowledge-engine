package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.AppendFile;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.TreeSet;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * Slice 7 plan §1 item 9: a store an earlier build wrote opens and keeps its rows. {@code log1-manifest2.zip} was
 * written by the build of commit 33d17d3, the last of log format 1 and manifest format 2, over {@link VectorFileTest}'s
 * schema: documents and chunks with vectors in three spaces, data both flushed and only in the log, index files that
 * hold the log back, and 20 commits with idempotency keys. {@code expected.txt} in it is {@link #dump} by that build.
 */
final class OldStoreTest {

    @Test
    void aStoreOfLogFormatOneOpensAndGoesOn() throws IOException {
        VectorFileTest v = new VectorFileTest();
        String expected = null;
        try (InputStream in = OldStoreTest.class.getResourceAsStream("/stores/log1-manifest2.zip")) {
            assertNotNull(in);
            ZipInputStream zip = new ZipInputStream(in);
            for (ZipEntry e; (e = zip.getNextEntry()) != null; ) {
                byte[] bytes = zip.readAllBytes();
                if (e.getName().equals("expected.txt")) {
                    expected = new String(bytes, StandardCharsets.UTF_8);
                    continue;
                }
                try (AppendFile f = v.io.create(e.getName())) {
                    f.append(bytes);
                    f.force();
                }
            }
        }
        v.io.syncDirectory();
        try {
            v.open();
            assertEquals(expected, dump(v.e));
            v.check();
            assertEquals(3, v.e.shard().vectors().loads(), "from their files, caught up from the old log");
            assertEquals(0, v.e.shard().vectors().builds());

            v.open();                                             // the log is of both formats now
            assertEquals(expected, dump(v.e));

            try (Txn t = v.e.begin(TxnOptions.snapshot())) {
                for (Id id : EntityCrashTest.ids(t, "chunk")) {
                    v.chunks.add(new Ref<>(id));
                }
            }
            v.churn(200, VectorFileTest.ALL);                     // flushed and compacted, beside what the old build wrote
            v.check();
            String after = dump(v.e);
            v.open();
            assertEquals(after, dump(v.e));
            v.check();
        } finally {
            v.close();
        }
    }

    /** Every document and chunk with its vectors, a line each. */
    static String dump(ShardEngine e) {
        StringBuilder out = new StringBuilder();
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            for (String table : new String[] {"doc", "chunk"}) {
                for (Id id : new TreeSet<>(EntityCrashTest.ids(t, table))) {
                    out.append(table).append(' ').append(id).append(' ').append(t.get(table, id).orElseThrow());
                    for (String space : new String[] {"doc@v1", "doc@v9"}) {
                        if (table.equals("chunk")) {
                            t.vector(table, id, space).ifPresent(x -> out.append(' ').append(space).append(' ')
                                    .append(Arrays.toString(x.vec().widened())));
                        }
                    }
                    out.append('\n');
                }
            }
        }
        return out.toString();
    }
}
