package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Timestamp;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

/**
 * A recorded history of transactions over registers (rows holding one value), and its checkers (slice 1 plan §8.3).
 * Concurrent test threads record what each transaction read, at which snapshot, and what each committed one wrote, at
 * which commit timestamp; afterwards the checkers say whether the history is one {@code SNAPSHOT} isolation allows.
 * Every value written must be distinct, so a read names the write it saw. Thread-safe.
 */
public final class History {

    /** A committed transaction: its snapshot, its commit timestamp, what it read and what it wrote. */
    public record Txn(Timestamp snapshot, Timestamp commit, Map<Id, Long> reads, Map<Id, Long> writes) {
    }

    /** A read-only transaction, or one that did not commit: its snapshot and what it read. */
    public record Reader(Timestamp snapshot, Map<Id, Long> reads) {
    }

    private final Map<Id, Long> initial;
    private final List<Txn> committed = new ArrayList<>();
    private final List<Reader> readers = new ArrayList<>();

    /** A history starting from these values, committed before any recorded transaction's snapshot. */
    public History(Map<Id, Long> initial) {
        this.initial = Map.copyOf(initial);
    }

    /** Records a committed transaction. {@code reads} maps each register read to the value seen ({@code null}: none). */
    public synchronized void committed(Timestamp snapshot, Timestamp commit, Map<Id, Long> reads,
                                       Map<Id, Long> writes) {
        committed.add(new Txn(snapshot, commit, new TreeMap<>(reads), new TreeMap<>(writes)));
    }

    /** Records the reads of a transaction that wrote nothing, or did not commit. */
    public synchronized void read(Timestamp snapshot, Map<Id, Long> reads) {
        readers.add(new Reader(snapshot, new TreeMap<>(reads)));
    }

    public synchronized int committedCount() {
        return committed.size();
    }

    public synchronized int readCount() {
        return readers.size() + committed.size();
    }

    /**
     * Snapshot consistency: every read, in every transaction, saw exactly the newest value committed at or below its
     * snapshot, or the initial value if there was none. No read saw a write from after its snapshot, missed one from
     * before it, or saw part of a commit.
     *
     * @return the violations, described; empty if none
     */
    public synchronized List<String> snapshotViolations() {
        List<Txn> byCommit = new ArrayList<>(committed);
        byCommit.sort(Comparator.comparing(Txn::commit));
        List<String> out = new ArrayList<>();
        List<Reader> all = new ArrayList<>(readers);
        for (Txn t : committed) {
            all.add(new Reader(t.snapshot, t.reads));
        }
        for (Reader r : all) {
            for (Map.Entry<Id, Long> read : r.reads.entrySet()) {
                Long expected = initial.get(read.getKey());
                for (Txn t : byCommit) {
                    if (t.commit.compareTo(r.snapshot) > 0) {
                        break;
                    }
                    if (t.writes.containsKey(read.getKey())) {
                        expected = t.writes.get(read.getKey());
                    }
                }
                if (!Objects.equals(expected, read.getValue())) {
                    out.add("at " + r.snapshot + " " + read.getKey() + " read " + read.getValue() + ", but "
                            + expected + " was the newest committed at or below it");
                }
            }
        }
        return out;
    }

    /**
     * First committer wins, so no update is lost: no committed transaction wrote a register that another committed
     * transaction wrote after its snapshot and before its own commit.
     *
     * @return the violations, described; empty if none
     */
    public synchronized List<String> lostUpdates() {
        List<String> out = new ArrayList<>();
        for (Txn a : committed) {
            for (Txn b : committed) {
                if (a == b || b.commit.compareTo(a.snapshot) <= 0 || b.commit.compareTo(a.commit) >= 0) {
                    continue;
                }
                for (Id k : a.writes.keySet()) {
                    if (b.writes.containsKey(k)) {
                        out.add(k + " was written at " + b.commit + ", after the snapshot " + a.snapshot
                                + " of a commit at " + a.commit + " that also wrote it");
                    }
                }
            }
        }
        return out;
    }

    /** Commit timestamps are distinct and every commit is above its snapshot. */
    public synchronized List<String> orderViolations() {
        List<String> out = new ArrayList<>();
        java.util.Set<Timestamp> seen = new java.util.HashSet<>();
        for (Txn t : committed) {
            if (!seen.add(t.commit)) {
                out.add("two commits at " + t.commit);
            }
            if (t.commit.compareTo(t.snapshot) <= 0) {
                out.add("a commit at " + t.commit + " not above its snapshot " + t.snapshot);
            }
        }
        return out;
    }
}
