package dev.vexelray.knowledge.storage.store;

import java.util.Iterator;

/** Something versions can be read from in {@link Version#ORDER}: a memtable or a segment. */
interface VersionSource {

    /**
     * The versions at or after {@code from}, in order. A segment's iterator may throw
     * {@link java.io.UncheckedIOException} if reading or checking a block fails.
     */
    Iterator<Version> from(Version from);
}
