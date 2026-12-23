package dev.vexelray.knowledge.storage.store;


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
    private volatile Covered last;

    /** Adds a version; a second write of one key at one timestamp replaces the first. Writer only. */
    void add(Version v) {
        if (!versions.add(v)) {
            versions.remove(v);
            versions.add(v);
        }
        bytes += v.footprint();
    }

    /** Records that every record of the log up to {@code last} is in this memtable or older storage. */
    void appliedThrough(Covered last) {
        this.last = last;
    }

    /** The log through the last record applied, or {@code null} if none was. */
    Covered last() {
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
