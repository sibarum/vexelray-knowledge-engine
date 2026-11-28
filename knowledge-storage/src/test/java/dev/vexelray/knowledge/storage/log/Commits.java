package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.time.Timestamp;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Random commit records for the log tests. */
final class Commits {

    private Commits() {
    }

    static CommitRecord random(Random r, long txnId) {
        List<CommitRecord.Write> writes = new ArrayList<>();
        int n = r.nextInt(5);
        for (int i = 0; i < n; i++) {
            byte[] key = new byte[1 + r.nextInt(12)];
            r.nextBytes(key);
            byte[] value = null;
            if (r.nextInt(4) > 0) {
                value = new byte[r.nextInt(r.nextInt(8) == 0 ? 300 : 30)];
                r.nextBytes(value);
            }
            writes.add(new CommitRecord.Write(r.nextInt(100), key, value));
        }
        byte[] idem = null;
        if (r.nextBoolean()) {
            idem = new byte[r.nextInt(17)];
            r.nextBytes(idem);
        }
        return new CommitRecord(txnId, new Timestamp(1_000_000 + txnId * 10, r.nextInt(3)), idem, writes);
    }
}
