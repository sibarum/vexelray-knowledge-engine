package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.time.Entropy;
import dev.vexelray.knowledge.vector.NearestIndex;
import dev.vexelray.knowledge.vector.VectorIndexPlugin;
import dev.vexelray.knowledge.vector.XxHash64;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Predicate;

/**
 * The shard's vector indexes, in memory (slice 4 plan §7.5, §7.6): one per declared index (so per metric) of each
 * space's vectors of each entity type, each built by its kind's plugin (architecture.md §10, §17 Q25). Derived from
 * the rows, never a source of truth. A declared kind the shard has no plugin for is not built, and searches by it
 * fall back to flat.
 *
 * <p><b>The feed.</b> The sequencer hands every published batch to {@link #applied} after applying it and before any
 * read at its timestamps is let through. Each write to a vector table goes on that table's <em>pending list</em>, in
 * commit order; {@code $table} writes keep the set of vector tables current in the same order, so no write to a new
 * one is missed.
 *
 * <p><b>The step</b> ({@link #step}) builds an index from its table's rows when its space appears or its indexes
 * change, then takes changes off the pending list and applies them to each graph, a commit at a time, advancing the
 * index's <em>watermark</em> W: every change at or below W is in the graphs. It rebuilds a graph whose dead nodes or
 * {@code dot} norm have outgrown it.
 *
 * <p><b>A search</b> at snapshot S ({@link #search}) needs S at or above the index's build. Entities changed in the
 * pending tail at or below S, and those the transaction itself wrote, are its <em>tail</em>: the graph's version of
 * them may be stale, so the graph leaves them out and the caller scores their versions at S flat. The caller re-scores
 * every answer from the rows read at S, so the graph decides only what is looked at, never what is returned.
 */
public final class VectorIndexes {

    /** One committed change to a vector table: the entity, its new vector row (null: none), and when. */
    private record Change(Timestamp ts, Id entity, byte[] row) {
    }

    /** One space's indexes over one entity table's vectors. */
    private static final class TableIndex {
        final int objectId;
        final Catalog.Table vectors;
        final EmbeddingDef space;
        final Map<ScoreMode, NearestIndex> graphs = new LinkedHashMap<>();
        final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        volatile boolean ready;
        /** Whether changes were applied since the last rebuild check. */
        boolean changed;
        Timestamp builtAt = Timestamp.MAX;
        Timestamp watermark = Timestamp.ZERO;

        TableIndex(Catalog.Table vectors, EmbeddingDef space) {
            this.objectId = vectors.id();
            this.vectors = vectors;
            this.space = space;
        }
    }

    /**
     * What a search found.
     *
     * @param ids       the graph's answers, accepted, nearest first in its metric
     * @param tail      the entities the graph left out, to be scored flat at the snapshot
     * @param visited   the nodes it looked at
     * @param exhausted whether it ran out of nodes rather than filling its beam
     */
    public record Hits(List<Id> ids, Set<Id> tail, int visited, boolean exhausted) {
    }

    /** How many changes the step applies at a time, at least: a commit is never split. */
    static final int BATCH = 1_000;

    private final Shard shard;
    private final Object feed = new Object();
    /** Guarded by {@code feed}: each vector table's pending changes, by object id. */
    private final Map<Integer, ArrayDeque<Change>> pending = new HashMap<>();
    /** Guarded by {@code feed}: the latest commit timestamp fed. */
    private Timestamp fed = Timestamp.ZERO;
    private volatile boolean catalogChanged = true;
    private final Map<Integer, TableIndex> indexes = new ConcurrentHashMap<>();

    VectorIndexes(Shard shard, Catalog.Schema schema) {
        this.shard = shard;
        for (Catalog.Table t : schema.byId().values()) {
            if (isVectorTable(t)) {
                pending.put(t.id(), new ArrayDeque<>());
            }
        }
    }

    private static boolean isVectorTable(Catalog.Table t) {
        return t.def().name().startsWith(EmbeddingDef.STORAGE_PREFIX);
    }

    // ---- the feed ----

    /** A published batch, in commit order: called by the sequencer after applying it, before reads at it. */
    void applied(List<CommitRecord> records) {
        synchronized (feed) {
            for (CommitRecord r : records) {
                for (CommitRecord.Write w : r.writes()) {
                    if (w.objectId() == SystemObjects.TABLE) {
                        catalogChanged = true;
                        if (w.isTombstone()) {
                            pending.remove((Integer) Keys.decode(w.key()).getFirst());
                        } else {
                            Catalog.Table t;
                            try {
                                t = Catalog.decode(w.value());
                            } catch (IOException e) {
                                throw new EngineException("a $table row is damaged", e);
                            }
                            if (isVectorTable(t)) {
                                pending.putIfAbsent(t.id(), new ArrayDeque<>());
                            }
                        }
                    } else if (w.objectId() == SystemObjects.EMBEDDING) {
                        catalogChanged = true;
                    } else {
                        ArrayDeque<Change> q = pending.get(w.objectId());
                        if (q != null) {
                            q.add(new Change(r.commitTs(), (Id) Keys.decode(w.key()).getLast(),
                                    w.isTombstone() ? null : w.value()));
                        }
                    }
                }
                if (r.commitTs().compareTo(fed) > 0) {
                    fed = r.commitTs();
                }
            }
        }
    }

    // ---- the step ----

    /** One bounded unit of work: a catalog refresh, one build, or a batch per index; answers whether there was any. */
    boolean step() throws IOException {
        boolean work = false;
        if (catalogChanged) {
            catalogChanged = false;
            refresh();
            work = true;
        }
        for (TableIndex ti : indexes.values()) {
            if (!ti.ready) {
                build(ti);
                return true;
            }
        }
        for (TableIndex ti : indexes.values()) {
            work |= drain(ti);
        }
        synchronized (feed) {
            for (Map.Entry<Integer, ArrayDeque<Change>> e : pending.entrySet()) {
                if (!indexes.containsKey(e.getKey()) && !e.getValue().isEmpty()) {
                    e.getValue().clear();                        // a space with no HNSW index
                }
            }
        }
        Timestamp horizon = shard.horizon();
        for (TableIndex ti : indexes.values()) {
            if (ti.ready && ti.changed) {
                ti.changed = false;
                if (ti.graphs.values().stream().anyMatch(g -> g.needsRebuild(horizon))) {
                    rebuild(ti, horizon);
                    work = true;
                }
            }
        }
        return work;
    }

    /** Matches the indexes to the catalog: one per vector table whose space has HNSW indexes, rebuilt if they change. */
    private void refresh() throws IOException {
        Catalog.Schema s = shard.catalog.at(shard.store, shard.sequencer.appliedWatermark());
        Set<Integer> wanted = new HashSet<>();
        for (Catalog.Table t : s.byId().values()) {
            if (!isVectorTable(t)) {
                continue;
            }
            EmbeddingDef space = s.embedding(EmbeddingDef.keyOfStorage(t.def().name())).orElse(null);
            if (space == null || space.indexes().isEmpty()) {
                continue;
            }
            wanted.add(t.id());
            TableIndex old = indexes.get(t.id());
            if (old == null || !old.space.indexes().equals(space.indexes())) {
                indexes.put(t.id(), new TableIndex(t, space));
            }
        }
        indexes.keySet().retainAll(wanted);
    }

    /** An index's randomness: seeded by the space, the table, the kind and the metric, so a rebuild draws the same. */
    private static Entropy entropy(TableIndex ti, String kind, ScoreMode metric) {
        return Entropy.seeded(XxHash64.hash((ti.vectors.def().name() + ":" + kind + ":" + metric.text())
                .getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Builds an index from its table's rows at the applied watermark B, each node from its row's commit timestamp;
     * drops the pending changes at or below B, which the rows already hold. Searches below B score flat.
     */
    private void build(TableIndex ti) throws IOException {
        ti.lock.writeLock().lock();
        try {
            Timestamp b = shard.sequencer.appliedWatermark();
            List<NearestIndex.Version> versions = new ArrayList<>();
            try (VersionStore.Cursor c = shard.store.scan(ti.objectId, new byte[0], null, b)) {
                while (c.next()) {
                    versions.add(new NearestIndex.Version((Id) Keys.decode(c.key()).getLast(), vec(ti, c.value()),
                            c.ts()));
                }
            }
            ti.graphs.clear();
            for (EmbeddingDef.VectorIndex def : ti.space.indexes()) {
                VectorIndexPlugin plugin = shard.settings.vectorIndexes().get(def.kind()).orElse(null);
                if (plugin == null) {
                    continue;                                   // no plugin here: searches by it go flat
                }
                NearestIndex index = plugin.create(ti.space, def, entropy(ti, def.kind(), def.metric()));
                index.load(versions);
                ti.graphs.put(def.metric(), index);
            }
            synchronized (feed) {
                ArrayDeque<Change> q = pending.get(ti.objectId);
                if (q != null) {
                    q.removeIf(ch -> ch.ts().compareTo(b) <= 0);
                }
            }
            ti.builtAt = b;
            ti.watermark = b;
            ti.ready = true;
        } finally {
            ti.lock.writeLock().unlock();
        }
    }

    /** Applies a batch of pending changes, whole commits, to every graph; advances the watermark. */
    private boolean drain(TableIndex ti) {
        List<Change> batch = new ArrayList<>();
        ti.lock.writeLock().lock();
        try {
            Timestamp w;
            synchronized (feed) {
                ArrayDeque<Change> q = pending.get(ti.objectId);
                if (q == null) {
                    return false;
                }
                while (!q.isEmpty() && (batch.size() < BATCH || q.peek().ts().equals(batch.getLast().ts()))) {
                    batch.add(q.poll());
                }
                w = q.isEmpty() ? fed : batch.getLast().ts();
            }
            for (Change ch : batch) {
                for (NearestIndex g : ti.graphs.values()) {
                    if (ch.row() == null) {
                        g.remove(ch.entity(), ch.ts());
                    } else {
                        g.put(ch.entity(), vec(ti, ch.row()), ch.ts());
                    }
                }
            }
            if (w.compareTo(ti.watermark) > 0) {
                ti.watermark = w;
            }
            ti.changed |= !batch.isEmpty();
            return !batch.isEmpty();
        } finally {
            ti.lock.writeLock().unlock();
        }
    }

    /** Rebuilds the graphs that need it, keeping what a snapshot at or above the GC horizon may read. */
    private void rebuild(TableIndex ti, Timestamp horizon) {
        ti.lock.writeLock().lock();
        try {
            for (Map.Entry<ScoreMode, NearestIndex> e : ti.graphs.entrySet()) {
                if (e.getValue().needsRebuild(horizon)) {
                    String kind = ti.space.indexes().stream().filter(v -> v.metric() == e.getKey()).findFirst()
                            .orElseThrow().kind();
                    e.setValue(e.getValue().rebuilt(horizon, entropy(ti, kind, e.getKey())));
                }
            }
            if (horizon.compareTo(ti.builtAt) > 0) {
                ti.builtAt = horizon;
            }
        } finally {
            ti.lock.writeLock().unlock();
        }
    }

    private static Vec vec(TableIndex ti, byte[] row) {
        try {
            Row r = RowCodec.decode(ti.vectors.def().types(), row);
            return Vec.decode(ti.space.type(), ti.space.dims(), (byte[]) r.get(Vectors.VEC));
        } catch (MalformedException | IllegalArgumentException e) {
            throw new EngineException("a vector row of " + ti.vectors.def().name() + " is damaged: " + e.getMessage(),
                    e);
        }
    }

    // ---- searching ----

    /**
     * Searches the {@code metric} index over {@code vectors} at snapshot {@code at}: up to {@code beam} entities that
     * {@code accept} takes, best first; the tail besides. Null if no graph can answer at {@code at}:
     * there is none, it is not built yet, or {@code at} is below its build.
     *
     * @param own the entities whose vectors the reading transaction itself wrote
     */
    public Hits search(Catalog.Table vectors, ScoreMode metric, Vec query, int beam, Timestamp at,
                       Predicate<Id> accept, Set<Id> own) {
        TableIndex ti = indexes.get(vectors.id());
        if (ti == null || !ti.ready) {
            return null;
        }
        ti.lock.readLock().lock();
        try {
            NearestIndex g = ti.graphs.get(metric);
            if (g == null || !ti.ready || at.compareTo(ti.builtAt) < 0) {
                return null;
            }
            Set<Id> tail = new HashSet<>(own);
            synchronized (feed) {
                ArrayDeque<Change> q = pending.get(ti.objectId);
                if (q != null) {
                    for (Change ch : q) {
                        if (ch.ts().compareTo(at) <= 0) {
                            tail.add(ch.entity());
                        }
                    }
                }
            }
            NearestIndex.Found f = g.search(query, beam, at, id -> !tail.contains(id) && accept.test(id));
            return new Hits(f.ids(), Set.copyOf(tail), f.visited(), f.exhausted());
        } finally {
            ti.lock.readLock().unlock();
        }
    }

    /** The watermark of the index over {@code vectors}, for tests; null if it has none ready. */
    public Timestamp watermark(Catalog.Table vectors) {
        TableIndex ti = indexes.get(vectors.id());
        return ti == null || !ti.ready ? null : ti.watermark;
    }
}
