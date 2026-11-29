package dev.vexelray.knowledge.time;

import dev.vexelray.knowledge.api.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The highest timestamp at which each key has been read (architecture.md §6.2), so that a commit writing a key is
 * stamped above every read already served on it, and readers never see the past change under them.
 *
 * <p>Keys are encoded keys, ordered as unsigned bytes. The cache holds disjoint intervals of keys, each with the
 * highest read timestamp over it: a point read covers {@code [key, key + 0x00)}, a scan covers its range. Reads
 * that overlap are split and merged so each key's answer is the highest read covering it.
 *
 * <p><b>Bounded.</b> It holds at most {@code capacity} intervals. Past that it evicts the interval with the lowest
 * timestamp and raises the <b>low-water mark</b> to that timestamp. Every key's answer is at least the low-water mark,
 * so eviction only ever raises answers: {@link #maxFor} is never below the highest read on a key, only sometimes above
 * it, which pushes some commits later than they need to be and never earlier. The Lean model's exact cache is the
 * same answers without the raising, so its safety results carry over ({@code proofs/KnowledgeProofs/Model.lean}).
 *
 * <p>Thread-safe: readers record from any thread, the sequencer asks.
 */
public final class TimestampCache {

    /** A disjoint interval {@code [start, end)}, {@code end == null} meaning unbounded, read at {@code ts}. */
    private record Interval(byte[] start, byte[] end, Timestamp ts, long id) {
    }

    private static final Comparator<byte[]> KEYS = Arrays::compareUnsigned;

    /** Eviction order: lowest timestamp first, then oldest. */
    private static final Comparator<Interval> EVICTION =
            Comparator.comparing(Interval::ts).thenComparingLong(Interval::id);

    private final int capacity;
    private final TreeMap<byte[], Interval> byStart = new TreeMap<>(KEYS);
    private final TreeSet<Interval> byTimestamp = new TreeSet<>(EVICTION);
    private Timestamp lowWater;
    private long nextId;

    /**
     * An empty cache.
     *
     * @param capacity the most intervals it holds; at least 1
     * @param lowWater every key's answer to start with: after a restart, a timestamp at or above every read the node
     *                 may have served before it
     */
    public TimestampCache(int capacity, Timestamp lowWater) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity " + capacity);
        }
        this.capacity = capacity;
        this.lowWater = lowWater;
    }

    /** Records a read of {@code key} at {@code ts}. */
    public synchronized void recordRead(byte[] key, Timestamp ts) {
        record(key.clone(), successor(key), ts);
    }

    /**
     * Records a scan of every key in {@code [from, to)} at {@code ts}, including keys not present: a later insert into
     * the range must be stamped above the scan too.
     *
     * @param to the exclusive end; {@code null} for no end
     */
    public synchronized void recordRange(byte[] from, byte[] to, Timestamp ts) {
        if (to == null || KEYS.compare(from, to) < 0) {
            record(from.clone(), to == null ? null : to.clone(), ts);
        }
    }

    /** The highest timestamp at which {@code key} may have been read: at least the low-water mark. */
    public synchronized Timestamp maxFor(byte[] key) {
        Map.Entry<byte[], Interval> e = byStart.floorEntry(key);
        if (e != null && endsAfter(e.getValue().end(), key)) {
            return Timestamp.max(lowWater, e.getValue().ts());
        }
        return lowWater;
    }

    /** The highest timestamp at which any key in {@code [from, to)} may have been read. */
    public synchronized Timestamp maxFor(byte[] from, byte[] to) {
        Timestamp max = lowWater;
        for (Interval i : overlapping(from, to)) {
            max = Timestamp.max(max, i.ts());
        }
        return max;
    }

    /** The answer for every key the cache holds nothing above. */
    public synchronized Timestamp lowWater() {
        return lowWater;
    }

    /** Intervals held, at most the capacity. */
    public synchronized int size() {
        return byStart.size();
    }

    private void record(byte[] a, byte[] b, Timestamp t) {
        if (t.compareTo(lowWater) <= 0) {
            return;                                   // the low-water mark already answers at least t
        }
        List<Interval> old = overlapping(a, b);
        for (Interval i : old) {
            remove(i);
        }
        byte[] cursor = a;
        for (Interval s : old) {
            if (KEYS.compare(s.start(), a) < 0) {
                put(s.start(), a, s.ts());            // the part of the first interval before the read
            }
            if (KEYS.compare(s.start(), cursor) > 0) {
                put(cursor, s.start(), t);            // a gap the read covers and nothing held
            }
            byte[] lo = KEYS.compare(s.start(), a) > 0 ? s.start() : a;
            byte[] hi = endsBefore(s.end(), b) ? s.end() : b;
            put(lo, hi, Timestamp.max(s.ts(), t));
            if (endsBefore(b, s.end())) {
                put(b, s.end(), s.ts());              // the part of the last interval after the read
            }
            cursor = hi;
        }
        if (cursor != null && (b == null || KEYS.compare(cursor, b) < 0)) {
            put(cursor, b, t);
        }
        while (byStart.size() > capacity) {
            Interval lowest = byTimestamp.first();
            remove(lowest);
            lowWater = Timestamp.max(lowWater, lowest.ts());
        }
    }

    /** Held intervals meeting {@code [a, b)}, in key order. */
    private List<Interval> overlapping(byte[] a, byte[] b) {
        List<Interval> out = new ArrayList<>();
        Map.Entry<byte[], Interval> before = byStart.lowerEntry(a);
        if (before != null && endsAfter(before.getValue().end(), a)) {
            out.add(before.getValue());
        }
        Map<byte[], Interval> from = b == null ? byStart.tailMap(a, true) : byStart.subMap(a, true, b, false);
        out.addAll(from.values());
        return out;
    }

    private void put(byte[] start, byte[] end, Timestamp ts) {
        if (ts.compareTo(lowWater) <= 0) {
            return;
        }
        Interval i = new Interval(start, end, ts, nextId++);
        byStart.put(start, i);
        byTimestamp.add(i);
    }

    private void remove(Interval i) {
        byStart.remove(i.start());
        byTimestamp.remove(i);
    }

    /** Whether an interval ending at {@code end} (exclusive, null unbounded) contains keys after {@code key}. */
    private static boolean endsAfter(byte[] end, byte[] key) {
        return end == null || KEYS.compare(end, key) > 0;
    }

    /** Whether end {@code x} comes strictly before end {@code y}, null being unbounded. */
    private static boolean endsBefore(byte[] x, byte[] y) {
        return x != null && (y == null || KEYS.compare(x, y) < 0);
    }

    /** The least key above {@code key}: {@code key} followed by a zero byte. */
    private static byte[] successor(byte[] key) {
        return Arrays.copyOf(key, key.length + 1);
    }
}
