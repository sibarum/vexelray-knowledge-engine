package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.vector.CoverageInfo;
import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The asynchronous embedding versions' trackers, one {@link Coverage} for each that is not retired (slice 6 plan §6.4):
 * the coverage step, which moves them, and the embedding work they hand out. In memory, and made again from the rows
 * when the shard opens (P-11).
 *
 * <p><b>Two locks.</b> The sequencer only appends what a commit wrote to the lists of the versions it concerns, under
 * {@link #feed}. Everything else is under this object, which the step holds for a batch of reads and then lets go.
 * Nothing waits for a commit while holding it: a commit may need the very driver that steps.
 */
final class Coverages {

    /** A version that follows an object, and which of its tables the object is, or holds the vectors of. */
    private record Follower(Coverage version, int table, boolean vectors) {
    }

    private final Shard shard;
    final EmbedSettings settings;

    private final Object feed = new Object();
    /** Guarded by {@code feed}: who follows each entity table and vector table. */
    private final Map<Integer, List<Follower>> followers = new HashMap<>();
    /** Guarded by {@code feed}: the latest commit fed. */
    private Timestamp fed;
    /** Guarded by {@code feed}: what was fed since the last {@link #published}, and whether a tracker waits for it. */
    private boolean catalogFed;
    private boolean queued;
    private boolean waiting;
    /** Guarded by {@code feed}: whether someone waits for a coverage, which any commit applied may bring. */
    private boolean awaited;

    private volatile boolean catalogChanged = true;
    /** Guarded by this: the trackers, by version key. */
    private final Map<String, Coverage> versions = new TreeMap<>();
    /** Guarded by this: the applied watermark the trackers were last matched to the catalog at. */
    private Timestamp matched = Timestamp.ZERO;
    /** Guarded by this: who waits for a coverage. */
    private final List<CoverageWait> waits = new ArrayList<>();

    Coverages(Shard shard, EmbedSettings settings) {
        this.shard = shard;
        this.settings = settings;
        this.fed = shard.sequencer.appliedWatermark();
    }

    // ---- the feed ----

    /** A published batch, in commit order: called by the sequencer after applying it, before reads at it are let through. */
    void applied(List<CommitRecord> records) {
        synchronized (feed) {
            for (CommitRecord r : records) {
                for (CommitRecord.Write w : r.writes()) {
                    if (w.objectId() == SystemObjects.EMBEDDING) {
                        catalogFed = true;
                    } else if (!followers.isEmpty()) {
                        for (Follower f : followers.getOrDefault(w.objectId(), List.of())) {
                            f.version().queue.add(new Coverage.Change(r.commitTs(),
                                    new Coverage.Entity(f.table(), w.key()),
                                    !f.vectors() ? Coverage.Kind.ROW : w.isTombstone() ? Coverage.Kind.UNEMBEDDED
                                            : Coverage.Kind.EMBEDDED));
                            queued = true;
                        }
                    }
                }
                fed = Timestamp.max(fed, r.commitTs());
            }
        }
    }

    /** Called after each publish, once reads at it are let through; answers whether the step has work from it. */
    boolean published() {
        synchronized (feed) {
            boolean work = queued || catalogFed || waiting || awaited;
            queued = false;
            waiting = false;
            if (catalogFed) {
                catalogFed = false;
                catalogChanged = true;
            }
            return work;
        }
    }

    // ---- what a tracker asks ----

    Timestamp watermark() {
        return shard.sequencer.appliedWatermark();
    }

    /** The applied watermark, if it has reached {@code from}; else {@code null}, and the step is woken when it may have. */
    Timestamp watermarkFrom(Timestamp from) {
        synchronized (feed) {
            waiting = true;                     // before the watermark is read, so a publish after that wakes the step
        }
        Timestamp w = watermark();
        if (w.isBefore(from)) {
            return null;
        }
        synchronized (feed) {
            waiting = false;
        }
        return w;
    }

    Catalog.Schema schema(Timestamp at) throws IOException {
        return shard.catalog.at(shard.store, at);
    }

    VersionStore store() {
        return shard.store;
    }

    /** Takes the first changes of {@code c}'s list at or below {@code to}, at most {@code n}. */
    List<Coverage.Change> changes(Coverage c, Timestamp to, int n) {
        List<Coverage.Change> out = new ArrayList<>();
        synchronized (feed) {
            while (out.size() < n && !c.queue.isEmpty() && !c.queue.peek().ts().isAfter(to)) {
                out.add(c.queue.poll());
            }
        }
        return out;
    }

    /** Whether nothing at or below {@code w}, an applied watermark, is left on {@code c}'s list. */
    boolean followed(Coverage c, Timestamp w) {
        synchronized (feed) {
            return c.queue.isEmpty() || c.queue.peek().ts().isAfter(w);
        }
    }

    // ---- the step ----

    /** A refresh if the versions changed, and a batch for each tracker; answers whether there was anything to do. */
    boolean step() throws IOException {
        boolean work = false;
        if (catalogChanged) {
            catalogChanged = false;
            refresh();
            work = true;
        }
        List<Coverage> each;
        synchronized (this) {
            each = List.copyOf(versions.values());
        }
        for (Coverage c : each) {
            synchronized (this) {
                work |= c.step();
            }
        }
        look();
        return work;
    }

    /** Matches the trackers to the catalog at the applied watermark: one for each asynchronous version not retired. */
    private synchronized void refresh() throws IOException {
        Timestamp at = watermark();
        Catalog.Schema s = schema(at);
        Map<String, Coverage> now = new TreeMap<>();
        synchronized (feed) {
            for (EmbeddingDef e : s.embeddings().values()) {
                if (!tracked(e)) {
                    continue;
                }
                List<Integer> entities = new ArrayList<>();
                List<Integer> vectors = new ArrayList<>();
                Timestamp created = Timestamp.ZERO;
                for (String t : e.tables()) {
                    Catalog.Table v = Shard.table(s, e.storage(t));
                    entities.add(Shard.table(s, t).id());
                    vectors.add(v.id());
                    // A vector table's catalog row is written once, as its version is created.
                    created = Timestamp.max(created, shard.store.version(SystemObjects.TABLE, v.catalogKey(), at).ts());
                }
                Coverage old = versions.get(e.key());
                now.put(e.key(), old != null && old.vectors.equals(vectors) ? old
                        : new Coverage(this, e, entities, vectors, created, fed));
            }
            followers.clear();
            for (Coverage c : now.values()) {
                for (int i = 0; i < c.entities.size(); i++) {
                    followers.computeIfAbsent(c.entities.get(i), k -> new ArrayList<>()).add(
                            new Follower(c, i, false));
                    followers.computeIfAbsent(c.vectors.get(i), k -> new ArrayList<>()).add(new Follower(c, i, true));
                }
            }
        }
        versions.clear();
        versions.putAll(now);
        matched = at;
    }

    private static boolean tracked(EmbeddingDef e) {
        return !e.synchronous() && e.state() != EmbeddingState.RETIRED;
    }

    // ---- coverage ----

    /** Refuses a version that is not tracked: a synchronous one, or one retired. */
    private static void requireTracked(EmbeddingDef e) {
        if (e.synchronous()) {
            throw new EngineException("embedding " + e.key() + " is synchronous: its vectors are written with their"
                    + " entities, not filled in after");
        }
        if (e.state() == EmbeddingState.RETIRED) {
            throw new EngineException("embedding " + e.key() + " is retired");
        }
    }

    /** How far {@code e} is covered; nothing yet for one the step has not come to. */
    synchronized CoverageInfo info(EmbeddingDef e) {
        requireTracked(e);
        Coverage c = versions.get(e.key());
        return c == null ? new CoverageInfo(e.key(), Timestamp.ZERO, Timestamp.ZERO, 0, true) : c.info();
    }

    /** What an asynchronous version not yet known to be filled is refused with, before the reason. */
    private static String cannot(String key) {
        return "embedding " + key + " cannot be active: ";
    }

    /**
     * Why {@code e}, asynchronous, cannot become active yet (P-14): its coverage has not reached its creation, so its
     * backfill is not done. {@code null} if it can. Waits for the tracker to reach {@code at}, and for a scan that has
     * found nothing amiss so far.
     */
    String unfilled(EmbeddingDef e, Timestamp at) {
        String why = await(e, at, true).get(shard.settings.waitMillis());
        return why.isEmpty() ? null : why;
    }

    /** The timestamp {@code e} is covered to in a snapshot at {@code at}; {@code null} if it is not followed. */
    synchronized Timestamp at(EmbeddingDef e, Timestamp at) {
        if (!tracked(e)) {
            return null;
        }
        Coverage c = versions.get(e.key());
        return c == null ? Timestamp.ZERO : c.at(at);
    }

    /**
     * Waits for {@code e}, in the catalog at {@code at}, to be covered to {@code at}, or if {@code filling}, for its
     * backfill to be known done or not as of it.
     */
    CoverageWait await(EmbeddingDef e, Timestamp at, boolean filling) {
        requireTracked(e);
        CoverageWait w = new CoverageWait(this, e.key(), at, filling);
        synchronized (this) {
            waits.add(w);
            synchronized (feed) {
                awaited = true;                 // before it is looked at, so a commit applied after that wakes the step
            }
        }
        look();
        return w;
    }

    /** How many wait, not counting those given up on. */
    synchronized int waits() {
        return (int) waits.stream().filter(w -> !w.over.isDone()).count();
    }

    /** Ends the waits that are over, and forgets those given up on. */
    private void look() {
        Map<CoverageWait, String> over = new LinkedHashMap<>();
        synchronized (this) {
            if (waits.isEmpty()) {
                return;
            }
            waits.removeIf(w -> {
                String why = w.over.isDone() ? "" : verdict(w);
                if (why != null) {
                    over.put(w, why);
                }
                return why != null;
            });
            synchronized (feed) {
                awaited = !waits.isEmpty();
            }
        }
        over.forEach((w, why) -> w.over.complete(why));     // with no lock held: it runs what the waiter asked for
    }

    /** Why {@code w} cannot be met, {@code ""} if it is, {@code null} while that is open. Under this object. */
    private String verdict(CoverageWait w) {
        Coverage c = versions.get(w.key);
        if (c == null) {
            return matched.isBefore(w.at) ? null : "embedding " + w.key + " was retired or dropped";
        }
        if (!w.filling) {
            return c.covers(w.at) ? "" : null;
        }
        String why = c.unfilled(w.at);
        return why == null || why.isEmpty() ? why : cannot(w.key) + why;
    }

    /** Why {@code w}, given up on, was not met in time. */
    synchronized String late(CoverageWait w) {
        if (w.filling) {
            return cannot(w.key) + "its tables are still being read to find what has no current vector";
        }
        Coverage c = versions.get(w.key);
        CoverageInfo i = c == null ? null : c.info();
        return "embedding " + w.key + " is covered to " + (i == null ? Timestamp.ZERO : i.covered()) + ", not to "
                + w.at + ": " + (i == null || i.scanning() ? "its tables are still being read to find what has no"
                + " current vector" : i.pending() + " entities have no current vector");
    }

    // ---- work ----

    /** Fewest candidates looked at together, since a role may not see some, and some may be done already. */
    private static final int LOOK = 32;

    /**
     * At most {@code n} entities without their current vector, the longest pending first, handed out to {@code role} for
     * the lease (P-9). Each is read at one snapshot of the role's; one it may not see or embed is passed over. It stops
     * once their sources pass {@code bytes}, so what is handed out fits the message it goes in.
     */
    List<EmbedWork> take(String key, int n, String role, long bytes) {
        if (n < 1) {
            throw new EngineException("take at least one entity, not " + n);
        }
        List<EmbedWork> out = new ArrayList<>();
        long size = 0;
        try (Transaction t = new Transaction(shard, TxnOptions.snapshot(), shard.hlc.now(), role, null)) {
            EmbeddingDef e = t.toEmbed(key);
            requireTracked(e);
            Coverage.Pending after = null;
            while (out.size() < n && size < bytes) {
                List<Coverage.Pending> next;
                synchronized (this) {
                    releaseRefused();
                    Coverage c = versions.get(key);
                    next = c == null ? List.of() : c.candidates(after, Math.max(LOOK, n - out.size()),
                            shard.settings.clock().nowMicros());
                }
                if (next.isEmpty()) {
                    break;
                }
                for (Coverage.Pending p : next) {
                    after = p;
                    EmbedWork w = t.work(e, e.tables().get(p.entity().table()), p.entity().id());
                    if (w != null && leased(key, p.entity(), w.token())) {
                        out.add(w);
                        size += bytes == Long.MAX_VALUE ? 0 : t.size(e, w);
                        if (out.size() == n || size >= bytes) {
                            break;
                        }
                    }
                }
            }
        }
        return out;
    }

    private synchronized boolean leased(String key, Coverage.Entity x, long token) {
        Coverage c = versions.get(key);
        return c != null && c.lease(x, token, shard.settings.clock().nowMicros());
    }

    /** A vector of version {@code key} refused, computed for {@code token}. */
    private record Refused(String key, Coverage.Entity entity, long token) {
    }

    /** Those not yet taken off the leases: the sequencer adds them, and must not wait for a tracker's batch. */
    private final ConcurrentLinkedQueue<Refused> refused = new ConcurrentLinkedQueue<>();

    /** A vector for {@code token} was refused: its entity, of {@code key}'s table {@code table}, may be handed out again. */
    void release(String key, int table, byte[] storageKey, long token) {
        refused.add(new Refused(key, new Coverage.Entity(table, storageKey), token));
    }

    /** Under this object. */
    private void releaseRefused() {
        for (Refused r = refused.poll(); r != null; r = refused.poll()) {
            Coverage c = versions.get(r.key());
            if (c != null) {
                c.release(r.entity(), r.token());
            }
        }
    }
}
