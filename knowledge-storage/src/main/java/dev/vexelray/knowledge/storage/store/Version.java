package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.time.Timestamp;

import java.util.Arrays;
import java.util.Comparator;

/**
 * One version of one key in one table or index: what the version store holds (slice 1 plan §7.1).
 *
 * <p>Versions are ordered by {@link #ORDER}: object id, then key as unsigned bytes with a prefix before anything
 * extending it, then commit timestamp <em>descending</em>. So all versions of a key are contiguous, newest first, and
 * "the newest version at or below S" is one seek to {@code (object, key, S)}. The order is a tuple order, not the
 * order of the bytes concatenated: keys have the prefix property (a parent's key begins its children's), and
 * concatenating a parent's key with its timestamp would interleave its versions with its children's.
 *
 * @param objectId the table or index
 * @param key      the encoded key
 * @param ts       the commit timestamp
 * @param value    the row or index value; {@code null} for a tombstone. Ignored by the order.
 */
public record Version(int objectId, byte[] key, Timestamp ts, byte[] value) {

    /** Object, key, then newest first. Two versions of one key at one timestamp are the same version. */
    public static final Comparator<Version> ORDER = (a, b) -> {
        int c = Integer.compare(a.objectId, b.objectId);
        if (c != 0) {
            return c;
        }
        c = Arrays.compareUnsigned(a.key, b.key);
        return c != 0 ? c : b.ts.compareTo(a.ts);
    };

    /** Where a seek for the newest version of {@code key} at or below {@code ts} starts. */
    public static Version seek(int objectId, byte[] key, Timestamp ts) {
        return new Version(objectId, key, ts, null);
    }

    public boolean isTombstone() {
        return value == null;
    }

    /** Whether {@code other} is a version of the same key of the same object. */
    public boolean sameKey(Version other) {
        return objectId == other.objectId && Arrays.equals(key, other.key);
    }

    /** Bytes this version takes in memory, roughly: what memtable sizing counts. */
    long footprint() {
        return 48L + key.length + (value == null ? 0 : value.length);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Version v && objectId == v.objectId && Arrays.equals(key, v.key) && ts.equals(v.ts)
                && Arrays.equals(value, v.value);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * (31 * objectId + Arrays.hashCode(key)) + ts.hashCode()) + Arrays.hashCode(value);
    }

    @Override
    public String toString() {
        return objectId + ":" + Arrays.toString(key) + "@" + ts + "=" + (value == null ? "∅" : value.length + "B");
    }
}
