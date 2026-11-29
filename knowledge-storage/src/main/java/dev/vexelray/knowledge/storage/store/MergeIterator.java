package dev.vexelray.knowledge.storage.store;

import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;

/**
 * Merges iterators that are each in {@link Version#ORDER} into one (slice 1 plan §7.3, the read path). The iterators
 * are given newest source first; when two hold the same version (object, key and timestamp), the newer source's copy
 * is taken and the other skipped, so a version briefly in both a memtable and the segment it was flushed to, or in
 * both a compaction's inputs and output, is read once.
 */
final class MergeIterator implements Iterator<Version> {

    private record Head(Version version, int source, Iterator<Version> rest) {
    }

    private final PriorityQueue<Head> heads = new PriorityQueue<>((a, b) -> {
        int c = Version.ORDER.compare(a.version, b.version);
        return c != 0 ? c : Integer.compare(a.source, b.source);
    });

    MergeIterator(List<Iterator<Version>> newestFirst) {
        for (int i = 0; i < newestFirst.size(); i++) {
            advance(i, newestFirst.get(i));
        }
    }

    @Override
    public boolean hasNext() {
        return !heads.isEmpty();
    }

    @Override
    public Version next() {
        Head h = heads.poll();
        if (h == null) {
            throw new NoSuchElementException();
        }
        advance(h.source, h.rest);
        while (!heads.isEmpty() && Version.ORDER.compare(heads.peek().version, h.version) == 0) {
            Head dup = heads.poll();
            advance(dup.source, dup.rest);
        }
        return h.version;
    }

    private void advance(int source, Iterator<Version> it) {
        if (it.hasNext()) {
            heads.add(new Head(it.next(), source, it));
        }
    }
}
