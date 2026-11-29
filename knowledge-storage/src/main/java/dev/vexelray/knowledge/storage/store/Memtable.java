package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.log.LogPosition;

import java.util.Iterator;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * The in-memory sorted buffer of recent versions (slice 1 plan §7.3): a concurrent skip list in {@link Version#ORDER}.
 * One writer (the sequencer applying commits), any number of readers. Once frozen it is never written again and is
 * flushed to a segment.
 */
final class Memtable implements VersionSource {

    private final ConcurrentSkipListSet<Version> versions = new ConcurrentSkipListSet<>(Version.ORDER);
    private volatile long bytes;
    private volatile LogPosition last;

    /** Adds a version; a second write of one key at one timestamp replaces the first. Writer only. */
    void add(Version v) {
        if (!versions.add(v)) {
            versions.remove(v);
            versions.add(v);
        }
        bytes += v.footprint();
    }

    /** Records that every commit up to the one at {@code position} is in this memtable or older storage. */
    void appliedThrough(LogPosition position) {
        last = position;
    }

    /** The log position of the last commit applied, or {@code null} if none was. */
    LogPosition last() {
        return last;
    }

    long bytes() {
        return bytes;
    }

    boolean isEmpty() {
        return versions.isEmpty();
    }

    int size() {
        return versions.size();
    }

    @Override
    public Iterator<Version> from(Version from) {
        return versions.tailSet(from, true).iterator();
    }

    Iterator<Version> all() {
        return versions.iterator();
    }
}
