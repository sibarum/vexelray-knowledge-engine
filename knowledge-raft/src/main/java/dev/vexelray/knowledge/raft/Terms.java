package dev.vexelray.knowledge.raft;

import java.util.Map;
import java.util.TreeMap;

/**
 * The term of every record in a log, which is all the core keeps of those that are on disk. Terms only rise along a
 * log, so it holds where each begins.
 *
 * <p>The log begins after its <b>base</b>: the last record that is no longer kept, because the applied state holds it.
 * Not thread-safe.
 */
public final class Terms {

    /** By the first index of each term, the base's under its own. */
    private final TreeMap<Long, Long> firsts = new TreeMap<>();
    private long base;
    private long last;

    /** An empty log after the record at {@code baseIndex}, of term {@code baseTerm}; 0 and 0 for a new one. */
    public Terms(long baseIndex, long baseTerm) {
        reset(baseIndex, baseTerm);
    }

    private void reset(long baseIndex, long baseTerm) {
        if (baseIndex < 0 || baseTerm < 0 || baseIndex == 0 && baseTerm != 0) {
            throw new IllegalArgumentException("a log after index " + baseIndex + " of term " + baseTerm);
        }
        firsts.clear();
        firsts.put(baseIndex, baseTerm);
        base = baseIndex;
        last = baseIndex;
    }

    /** Adds the next record's term. */
    public Terms add(long term) {
        if (term < lastTerm()) {
            throw new IllegalArgumentException("term " + term + " after " + lastTerm());
        }
        last++;
        if (term > firsts.lastEntry().getValue()) {
            firsts.put(last, term);
        }
        return this;
    }

    /** Adds the records after the last up to {@code index}, all of the last one's term. */
    public Terms addUpTo(long index) {
        if (index < last) {
            throw new IllegalArgumentException("up to " + index + " after " + last);
        }
        last = index;
        return this;
    }

    /** The index before the first record kept. */
    public long base() {
        return base;
    }

    /** The last record's index; the base if there is none. */
    public long last() {
        return last;
    }

    /** The last record's term, or the base's. */
    public long lastTerm() {
        return firsts.lastEntry().getValue();
    }

    /** The term of the record at {@code index}, which is the base or kept. */
    public long at(long index) {
        if (index < base || index > last) {
            throw new IllegalArgumentException("index " + index + ", where the log has " + base + " to " + last);
        }
        return firsts.floorEntry(index).getValue();
    }

    /** The first index known to have the term of the record at {@code index}. */
    long firstOfTerm(long index) {
        at(index);
        return firsts.floorKey(index);
    }

    /** Drops the records from {@code index} on, which a leader has others for. */
    void cut(long index) {
        if (index <= base || index > last) {
            throw new IllegalArgumentException("cut at " + index + ", where the log has " + base + " to " + last);
        }
        firsts.tailMap(index, true).clear();
        last = index - 1;
    }

    /** Moves the base up to {@code index}: the records up to it are no longer kept. */
    void drop(long index) {
        long term = at(index);
        firsts.headMap(index, true).clear();
        firsts.put(index, term);
        base = index;
    }

    /** Replaces everything with an empty log after a copied state. */
    void copied(long index, long term) {
        reset(index, term);
    }

    @Override
    public String toString() {
        StringBuilder s = new StringBuilder("(").append(base).append(',').append(last).append(']');
        for (Map.Entry<Long, Long> e : firsts.entrySet()) {
            s.append(' ').append(e.getKey()).append('@').append(e.getValue());
        }
        return s.toString();
    }
}
