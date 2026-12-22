package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.api.Timestamp;

import java.util.Arrays;

/**
 * When some objects of a store changed (slice 6 plan §6.11), kept as commits are applied: what lets whoever holds
 * something decoded from them know, without reading them, that it still stands. {@link VersionStore#follow} makes one.
 *
 * <p>Between two neighbouring times nothing in the objects changed, so their rows at {@link #asOf asOf(S)} are their
 * rows at S.
 */
public final class Changes {

    /** Times kept. Snapshots older than all of them are answered by reading. */
    static final int KEPT = 1_024;

    private final int[] objects;
    /** Ascending, never empty; the first is the newest change when the following began. Replaced, never written. */
    private volatile Timestamp[] times;
    /** Whether a change came with a timestamp below one already noted: nothing is known any more. */
    private volatile boolean lost;

    Changes(int[] objects, Timestamp newest) {
        this.objects = objects.clone();
        this.times = new Timestamp[] {newest};
    }

    /** Whether a write to {@code objectId} is one of these. */
    boolean covers(int objectId) {
        for (int o : objects) {
            if (o == objectId) {
                return true;
            }
        }
        return false;
    }

    /** Notes a commit that wrote to the objects, after all its versions can be read. The applier only. */
    void note(Timestamp ts) {
        Timestamp[] t = times;
        int c = ts.compareTo(t[t.length - 1]);
        if (c < 0) {
            lost = true;
        } else if (c > 0) {
            int from = t.length < KEPT ? 0 : 1;
            Timestamp[] next = Arrays.copyOfRange(t, from, t.length + 1);
            next[next.length - 1] = ts;
            times = next;
        }
    }

    /**
     * The newest change at or below {@code at} of those applied: the objects read the same at both. {@code null} if
     * that is not known, because {@code at} is before every change kept.
     *
     * @param at a snapshot by which every commit to these objects is applied, or {@link Timestamp#MAX} for whatever
     *           is applied now
     */
    public Timestamp asOf(Timestamp at) {
        Timestamp[] t = times;
        if (lost) {
            return null;
        }
        for (int i = t.length - 1; i >= 0; i--) {         // nearly always the last
            if (t[i].compareTo(at) <= 0) {
                return t[i];
            }
        }
        return null;
    }
}
