package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.vector.CoverageInfo;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * The tracker of one asynchronous embedding version (slice 6 plan §6.4): which of its entities lack their current
 * vector, and so how far it is covered. The model is {@code Tracker} in {@code proofs/KnowledgeProofs/Coverage.lean},
 * from which a report is sound and never falls.
 *
 * <p><b>Following.</b> The commits after its position are followed up to a target, an applied watermark, in bounded
 * batches. Every entity they name is looked at <em>as of the target</em>, so the position moves, and the report with
 * it, only once the last of them is followed. One without its current vector is pending since the first of those
 * commits to name it, unless it was pending before. A vector that lands is of its entity's sources there
 * ({@code vector_matches}), so the entity was current at that commit, and is pending only since what came after: else one
 * edited without pause would be pending from the start for good, holding the report back and the work list's head.
 *
 * <p><b>Scanning.</b> The tables are read in key order at the position, when the tracker starts and when more is
 * pending than the bound. Entities past the scan's place are left for it to reach. One it finds pending counts as
 * pending since the beginning, since its row does not say when its sources last changed. The report stays where it is
 * while a scan is in progress. A scan waits while half the bound is pending, which leaves room for the entities that
 * writers make pending behind it.
 *
 * <p>All of it is guarded by the {@link Coverages} it belongs to, but for {@link #queue}, which its feed guards.
 */
final class Coverage {

    /** How many changes a step follows, and how many entities it scans, at most. */
    static final int BATCH = 1_000;

    private static final byte[] START = new byte[0];

    /** An entity: which of the version's tables it is in, and its storage key, which its vector has too. */
    record Entity(int table, byte[] key) implements Comparable<Entity> {

        @Override
        public int compareTo(Entity o) {
            int c = Integer.compare(table, o.table);
            return c != 0 ? c : Arrays.compareUnsigned(key, o.key);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Entity e && compareTo(e) == 0;
        }

        @Override
        public int hashCode() {
            return 31 * Arrays.hashCode(key) + table;
        }

        Id id() {
            return (Id) Keys.decode(key).getLast();
        }
    }

    /** A pending entity, and the commit that made it so: the work list's order, the longest pending first. */
    record Pending(Timestamp since, Entity entity) implements Comparable<Pending> {

        @Override
        public int compareTo(Pending o) {
            int c = since.compareTo(o.since);
            return c != 0 ? c : entity.compareTo(o.entity);
        }
    }

    /** What a commit did to an entity: wrote or deleted its row, removed its vector, or gave it one. */
    enum Kind { ROW, UNEMBEDDED, EMBEDDED }

    record Change(Timestamp ts, Entity entity, Kind kind) {
    }

    /** Work handed out: until when, in physical time, and for which sources. */
    private record Lease(long until, long token) {
    }

    private final Coverages of;
    final EmbeddingDef space;
    /** The entity tables' ids and the vector tables', in the version's order. */
    final List<Integer> entities;
    final List<Integer> vectors;
    /** When the version was created: what its coverage must reach for it to become active (P-14). */
    final Timestamp created;
    /** The latest commit fed before this was: only at or above it does the store hold what the queue lacks. */
    private final Timestamp from;
    /** Guarded by the feed: the changes not yet followed, in commit order. */
    final ArrayDeque<Change> queue = new ArrayDeque<>();

    private boolean started;
    private Timestamp position = Timestamp.ZERO;
    /** What is being followed up to; {@code null} when the position is all that was followed. */
    private Timestamp target;
    private final TreeMap<Entity, Timestamp> pending = new TreeMap<>();
    private final TreeSet<Pending> bySince = new TreeSet<>();
    /** The scan's place: the next entity to look at; {@code null} when no scan is in progress. */
    private Entity scan;
    private Timestamp covered = Timestamp.ZERO;
    /** What was reported, by the position it was reported at: what a snapshot older than the position is answered by. */
    private final TreeMap<Timestamp, Timestamp> reported = new TreeMap<>();

    /** How many reports are kept: each that raised the coverage of late, and ever fewer of the older. */
    private static final int REPORTS = 4_096;
    /** In the order made, so the first to end is first. */
    private final LinkedHashMap<Entity, Lease> leases = new LinkedHashMap<>();

    Coverage(Coverages of, EmbeddingDef space, List<Integer> entities, List<Integer> vectors, Timestamp created,
             Timestamp from) {
        this.of = of;
        this.space = space;
        this.entities = List.copyOf(entities);
        this.vectors = List.copyOf(vectors);
        this.created = created;
        this.from = from;
    }

    // ---- the step ----

    /** Follows a batch of changes, then scans a batch of entities; answers whether there was anything to do. */
    boolean step() throws IOException {
        if (!started) {
            Timestamp w = of.watermarkFrom(from);
            if (w == null) {
                return false;
            }
            started = true;
            position = w;
            scan = new Entity(0, START);
        }
        Timestamp to = target != null ? target : Timestamp.max(position, of.watermark());
        Catalog.Schema schema = of.schema(to);
        if (!vectors.stream().allMatch(schema.byId()::containsKey)) {
            return false;                       // dropped: the refresh that its catalog write wakes forgets this
        }
        target = to;
        List<Change> batch = of.changes(this, to, BATCH);
        follow(batch, schema);
        if (batch.size() == BATCH) {
            return true;                        // there may be more at or below the target
        }
        position = target;
        target = null;
        report();
        if (pending.size() > of.settings.pending()) {
            pending.clear();
            bySince.clear();
            scan = new Entity(0, START);
        }
        boolean scanned = scan(schema);
        report();
        return scanned || !batch.isEmpty();
    }

    private void follow(List<Change> batch, Catalog.Schema schema) throws IOException {
        // For each entity named: when its last vector landed, and the first change after that, if any.
        Map<Entity, Timestamp> landed = new HashMap<>();
        for (Change c : batch) {
            if (c.kind() == Kind.EMBEDDED) {
                landed.put(c.entity(), c.ts());
            }
            if (c.kind() != Kind.ROW) {
                leases.remove(c.entity());      // the work is done, though its sources may have changed again since
            }
        }
        Map<Entity, Timestamp> first = new LinkedHashMap<>();
        for (Change c : batch) {
            Timestamp at = landed.get(c.entity());
            if (at == null || c.ts().isAfter(at)) {
                first.putIfAbsent(c.entity(), c.ts());
            }
        }
        landed.forEach(first::putIfAbsent);     // what follows the landing, if anything, is in a later batch
        for (Map.Entry<Entity, Timestamp> e : first.entrySet()) {
            Entity x = e.getKey();
            if (scan != null && x.compareTo(scan) >= 0) {
                leases.remove(x);                               // the scan's to look at; its lease may be done with
            } else {
                boolean current = current(schema, x);
                if (current || landed.containsKey(x)) {
                    Timestamp since = pending.remove(x);
                    if (since != null) {
                        bySince.remove(new Pending(since, x));
                    }
                    leases.remove(x);
                }
                if (!current && !pending.containsKey(x)) {
                    pend(x, e.getValue());
                }
            }
        }
    }

    private void pend(Entity x, Timestamp since) {
        pending.put(x, since);
        bySince.add(new Pending(since, x));
    }

    /** Whether {@code x} is gone, or has the vector of its sources, as of the target. */
    private boolean current(Catalog.Schema schema, Entity x) throws IOException {
        Catalog.Table t = schema.byId().get(entities.get(x.table()));
        Catalog.Table v = schema.byId().get(vectors.get(x.table()));
        byte[] row = of.store().get(t.id(), x.key(), target);
        if (row == null) {
            return true;
        }
        byte[] vector = of.store().get(v.id(), x.key(), target);
        return vector != null && Vectors.current(space, t.def(), Shard.decode(t, row), Shard.decode(v, vector));
    }

    /** Looks at the next entities at the position, each beside its vector: both tables are in the same key order. */
    private boolean scan(Catalog.Schema schema) throws IOException {
        int room = Math.max(1, of.settings.pending() / 2);
        if (scan == null || pending.size() >= room) {
            return false;
        }
        int looked = 0;
        while (scan != null && looked < BATCH && pending.size() < room) {
            int i = scan.table();
            Catalog.Table t = schema.byId().get(entities.get(i));
            Catalog.Table v = schema.byId().get(vectors.get(i));
            boolean ended = false;
            try (VersionStore.Cursor rows = of.store().scan(t.id(), scan.key(), null, position);
                 VersionStore.Cursor vecs = of.store().scan(v.id(), scan.key(), null, position)) {
                boolean more = vecs.next();
                while (looked < BATCH && pending.size() < room) {
                    if (!rows.next()) {
                        ended = true;
                        break;
                    }
                    looked++;
                    byte[] key = rows.key();
                    while (more && Arrays.compareUnsigned(vecs.key(), key) < 0) {
                        more = vecs.next();
                    }
                    if (!more || !Arrays.equals(vecs.key(), key) || !Vectors.current(space, t.def(),
                            Shard.decode(t, rows.value()), Shard.decode(v, vecs.value()))) {
                        pend(new Entity(i, key), Timestamp.ZERO);
                    }
                    scan = new Entity(i, Arrays.copyOf(key, key.length + 1));       // the least key above it
                }
            }
            if (ended) {
                scan = i + 1 < entities.size() ? new Entity(i + 1, START) : null;
            }
        }
        return true;
    }

    /** Forgets every second one of the older half of the reports: a snapshot between two is answered by the one before. */
    private void thin() {
        Iterator<Timestamp> each = reported.keySet().iterator();
        for (int i = 0; i < REPORTS / 2; i++) {
            each.next();
            if (i % 2 == 1) {
                each.remove();
            }
        }
    }

    /** Raises the report to what the position and the pending entities allow, unless a scan is in progress. */
    private void report() {
        if (scan != null) {
            return;
        }
        Timestamp c = position;
        if (!bySince.isEmpty()) {
            Timestamp since = bySince.first().since();
            c = since.equals(Timestamp.ZERO) ? since : Timestamp.min(c, since.previous());
        }
        covered = Timestamp.max(covered, c);
        if (reported.isEmpty() || covered.isAfter(reported.lastEntry().getValue())) {
            reported.put(position, covered);
            if (reported.size() > REPORTS) {
                thin();
            }
        }
    }

    /** Moves to the applied watermark if nothing at or below it is left to follow, as when nobody writes. */
    private void settle() {
        settle(of.watermark());
    }

    /** Moves to {@code w}, at or below the applied watermark, likewise. */
    private void settle(Timestamp w) {
        if (started && target == null) {
            if (w.isAfter(position) && of.followed(this, w)) {
                position = w;
                report();
            }
        }
    }

    // ---- what it answers ----

    CoverageInfo info() {
        settle();
        return new CoverageInfo(space.key(), covered, position, pending.size(), scan != null || !started);
    }

    /** Whether it is covered to {@code at}. */
    boolean covers(Timestamp at) {
        settle();
        return !covered.isBefore(at);
    }

    /**
     * The timestamp it is known to be covered to in a snapshot at {@code at}. What was reported at a position promises
     * only of snapshots at or above it: one below may show an entity whose vector landed since.
     */
    Timestamp at(Timestamp at) {
        settle(Timestamp.min(of.watermark(), at));
        if (!position.isAfter(at)) {
            return covered;
        }
        Map.Entry<Timestamp, Timestamp> r = reported.floorEntry(at);
        return r == null ? Timestamp.ZERO : r.getValue();
    }

    /**
     * Whether the backfill is done, as of {@code at}: everything at or before the version's creation has its vector.
     *
     * @return the reason if not, {@code ""} if it is, and {@code null} if that is not known yet
     */
    String unfilled(Timestamp at) {
        settle();
        if (covered.compareTo(created) >= 0) {
            return "";
        }
        if (!started || position.isBefore(at) || bySince.isEmpty() || bySince.first().since().isAfter(created)) {
            return null;
        }
        Entity x = bySince.first().entity();
        return space.tables().get(x.table()) + " " + x.id() + " has no current vector, nor have " + (pending.size() - 1)
                + (scan == null ? "" : " or more") + " others";
    }

    // ---- work ----

    /** At most {@code n} pending entities not handed out, after {@code after} in the list's order. */
    List<Pending> candidates(Pending after, int n, long now) {
        List<Pending> out = new ArrayList<>();
        if (full(now)) {
            return out;
        }
        for (Pending p : after == null ? bySince : bySince.tailSet(after, false)) {
            if (out.size() == n) {
                break;
            }
            if (!leases.containsKey(p.entity())) {
                out.add(p);
            }
        }
        return out;
    }

    /** Whether as many are out for work as may be, once the leases that have ended are dropped. */
    boolean full(long now) {
        for (Iterator<Lease> it = leases.values().iterator(); it.hasNext() && it.next().until() <= now; ) {
            it.remove();
        }
        return leases.size() >= of.settings.inflight();
    }

    /** Hands {@code x} out for the sources {@code token} stands for, unless it is out already or no longer pending. */
    boolean lease(Entity x, long token, long now) {
        if (full(now) || leases.containsKey(x) || !pending.containsKey(x)) {
            return false;
        }
        leases.put(x, new Lease(now + of.settings.leaseMicros(), token));
        return true;
    }

    /** The vector for {@code token} was refused: {@code x} may be handed out again. A later lease is not ended. */
    void release(Entity x, long token) {
        Lease l = leases.get(x);
        if (l != null && l.token() == token) {
            leases.remove(x);
        }
    }
}
