package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.time.Timestamp;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/**
 * The reference the version store is checked against: every commit applied, read by brute force. Plus random commits
 * over a small key space full of prefixes (as hierarchies make), and a reader of a store's whole state.
 */
final class Model {

    static final int[] OBJECTS = {1, 2, 3};

    /** Keys where one is often a prefix of another: [], [1], [1,0], [1,0,0], [1,1], [2]... */
    static final List<byte[]> KEYS = new ArrayList<>();

    static {
        byte[] alphabet = {0, 1, 2, (byte) 0xFF};
        KEYS.add(new byte[0]);
        for (byte a : alphabet) {
            KEYS.add(new byte[] {a});
            for (byte b : alphabet) {
                KEYS.add(new byte[] {a, b});
                KEYS.add(new byte[] {a, b, 0});
            }
        }
    }

    final List<CommitRecord> commits = new ArrayList<>();

    void apply(CommitRecord c) {
        commits.add(c);
    }

    /** The newest value of a key at or below {@code at} after the first {@code n} commits; null if none or deleted. */
    static byte[] get(List<CommitRecord> commits, int object, byte[] key, Timestamp at) {
        byte[] value = null;
        Timestamp best = null;
        for (CommitRecord c : commits) {
            if (c.commitTs().compareTo(at) > 0 || (best != null && c.commitTs().compareTo(best) < 0)) {
                continue;
            }
            for (CommitRecord.Write w : c.writes()) {
                if (w.objectId() == object && Arrays.equals(w.key(), key)) {
                    value = w.value();
                    best = c.commitTs();
                }
            }
        }
        return value;
    }

    /** Every live key of every object at {@code at}, as "object:key" to value, in order. */
    static Map<String, String> state(List<CommitRecord> commits, Timestamp at) {
        Map<String, String> out = new TreeMap<>();
        for (int o : OBJECTS) {
            for (byte[] k : KEYS) {
                byte[] v = get(commits, o, k, at);
                if (v != null) {
                    out.put(o + ":" + Arrays.toString(k), Arrays.toString(v));
                }
            }
        }
        return out;
    }

    /** The same, read from a store by scanning each object. */
    static Map<String, String> state(VersionStore store, Timestamp at) throws IOException {
        Map<String, String> out = new LinkedHashMap<>();
        for (int o : OBJECTS) {
            try (VersionStore.Cursor c = store.scan(o, new byte[0], null, at)) {
                while (c.next()) {
                    out.put(o + ":" + Arrays.toString(c.key()), Arrays.toString(c.value()));
                }
            }
        }
        return new TreeMap<>(out);
    }

    /** A random commit at {@code ts}: one to three writes to distinct keys, a quarter of them deletes. */
    static CommitRecord commit(Random r, long txn, Timestamp ts) {
        List<CommitRecord.Write> writes = new ArrayList<>();
        int n = 1 + r.nextInt(3);
        List<String> used = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int o = OBJECTS[r.nextInt(OBJECTS.length)];
            byte[] k = KEYS.get(r.nextInt(KEYS.size()));
            String id = o + ":" + Arrays.toString(k);
            if (used.contains(id)) {
                continue;
            }
            used.add(id);
            byte[] v = null;
            if (r.nextInt(4) > 0) {
                v = new byte[1 + r.nextInt(r.nextInt(10) == 0 ? 120 : 12)];
                r.nextBytes(v);
            }
            writes.add(new CommitRecord.Write(o, k, v));
        }
        return new CommitRecord(txn, ts, null, writes);
    }
}
