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
import dev.vexelray.knowledge.storage.log.LogFormat;
import dev.vexelray.knowledge.storage.log.LogPosition;
import dev.vexelray.knowledge.storage.log.LogRecord;
import dev.vexelray.knowledge.storage.store.IndexFile;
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
 * The shard's vector indexes (slice 4 plan §7.5, §7.6): one per declared index (so per metric) of each space's vectors
 * of each entity type, each built by its kind's plugin (architecture.md §10, §17 Q25). Derived from the rows, never a
 * source of truth. A declared kind the shard has no plugin for is not built, and searches by it fall back to flat.
 *
 * <p><b>The feed.</b> The sequencer hands every published batch to {@link #applied} after applying it and before any
 * read at its timestamps is let through. Each write to a vector table goes on that table's <em>pending list</em>, in
 * commit order, with its log position; {@code $table} writes keep the set of vector tables current in the same order,
 * so no write to a new one is missed. On open, the commits the log still holds are fed the same way.
 *
 * <p><b>The step</b> ({@link #step}) loads an index from its file, or builds it from its table's rows when its space
 * appears, its indexes change, or its file is missing, damaged or of another format or declaration; then takes changes
 * off the pending list and applies them to each graph, a commit at a time, advancing the index's <em>watermark</em> W:
 * every change at or below W is in the graphs. It rebuilds a graph whose dead nodes or {@code dot} norm have outgrown
 * it, and checkpoints an index to a new file now and then ({@link CheckpointPolicy}).
 *
 * <p><b>Files</b> ({@link IndexFileFormat}). One per space and entity table, holding every graph of its indexes, named
 * in the store's manifest with the log position its catch-up starts at: the first change it does not hold may be no
 * earlier. The log is kept from there; until a checkpoint names a position, the pin ({@link #pinnedSegment}) keeps it.
 * A crash mid-write leaves the previous file.
 *
 * <p><b>A search</b> at snapshot S ({@link #search}) needs S at or above the index's build. Entities changed in the
 * pending tail at or below S, and those the transaction itself wrote, are its <em>tail</em>: the graph's version of
 * them may be stale, so the graph leaves them out and the caller scores their versions at S flat. The caller re-scores
 * every answer from the rows read at S, so the graph decides only what is looked at, never what is returned.
 */
public final class VectorIndexes {

    /** One committed change to a vector table: the entity, its new vector row (null: none), when, and where logged. */
    private record Change(Timestamp ts, Id entity, byte[] row, LogPosition pos) {
    }

    /** Randomness that counts its draws, so a graph read from a file draws on from where it stopped. */
    private static final class Counted implements Entropy {
        final Entropy inner;
        long draws;

        Counted(Entropy inner) {
            this.inner = inner;
        }

        @Override
        public long nextLong() {
            draws++;
            return inner.nextLong();
        }
    }

    /** One space's indexes over one entity table's vectors. */
    private static final class TableIndex {
        final int objectId;
        final Catalog.Table vectors;
        final EmbeddingDef space;
        final Map<ScoreMode, NearestIndex> graphs = new LinkedHashMap<>();
        final Map<ScoreMode, Counted> entropies = new HashMap<>();
        final ReentrantReadWriteLock lock = new ReentrantReadWriteLock();
        volatile boolean ready;
        /** Whether changes were applied since the last rebuild check. */
        boolean changed;
        Timestamp builtAt = Timestamp.MAX;
        Timestamp watermark = Timestamp.ZERO;
        /** Changes applied since the last checkpoint. */
        long unsaved;
        /** Physical time of the last checkpoint, or of the load. */
        long savedAtMicros;
        /** Whether a checkpoint is due whatever the policy says: after a build or a rebuild. */
        volatile boolean saveDue;
        /** Whether some graph keeps no file, so the index is rebuilt on every open and never checkpointed. */
        boolean fileless;

        TableIndex(Catalog.Table vectors, EmbeddingDef space) {
            this.objectId = vectors.id();
            this.vectors = vectors;
            this.space = space;
        }

        String fileKey() {
            return FILE_KEY_PREFIX + objectId;
        }
    }

    /**
     * What a search found.
     *
     * @param ids       the graph's answers, accepted, nearest first in its metric
     * @param tail      the entities the graph left out, to be scored flat at the snapshot
     * @param unplaced  accepted entities the graph holds but cannot place in its metric (zero vectors under
     *                  {@code cosine} or {@code l2_unit}), to be scored like the tail
     * @param visited   the nodes it looked at
     * @param exhausted whether it ran out of nodes rather than filling its beam
     */
    public record Hits(List<Id> ids, Set<Id> tail, List<Id> unplaced, int visited, boolean exhausted) {
    }

    /** How many changes the step applies at a time, at least: a commit is never split. */
    static final int BATCH = 1_000;

    /** The prefix of the store's keys for these indexes' files; the vector table's object id follows. */
    static final String FILE_KEY_PREFIX = "vectors:";

    private final Shard shard;
    private final Object feed = new Object();
    /** Guarded by {@code feed}: each vector table's pending changes, by object id. */
    private final Map<Integer, ArrayDeque<Change>> pending = new HashMap<>();
    /** Guarded by {@code feed}: the latest commit timestamp fed. */
    private Timestamp fed = Timestamp.ZERO;
    /** Guarded by {@code feed}: where the latest commit fed was logged; any later change is logged after it. */
    private LogPosition lastFed;
    private volatile boolean catalogChanged = true;
    private final Map<Integer, TableIndex> indexes = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicInteger loads = new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger builds = new java.util.concurrent.atomic.AtomicInteger();
    /** Whether the files the manifest names were matched to the indexes since open. */
    private boolean filesMatched;

    VectorIndexes(Shard shard, Catalog.Schema schema) {
        this.shard = shard;
        for (Catalog.Table t : schema.byId().values()) {
            if (isVectorTable(t)) {
                pending.put(t.id(), new ArrayDeque<>());
            }
        }
        // The commits the log still holds: those after an index file's checkpoint are its catch-up. Loading or
        // building an index drops what it already holds.
        LogPosition last = null;
        for (LogRecord r : shard.store.recovered().records()) {
            if (r.type() == LogFormat.COMMIT) {
                feed(r.commit(), r.position());
                last = r.position();
            }
        }
        lastFed = last != null ? last : new LogPosition(shard.store.logSegment(), 0);
        shard.store.logPin(this::pinnedSegment);
    }

    private static boolean isVectorTable(Catalog.Table t) {
        return t.def().name().startsWith(EmbeddingDef.STORAGE_PREFIX);
    }

    // ---- the feed ----

    /** A published batch, in commit order, with where each was logged: called by the sequencer after applying it. */
    void applied(List<CommitRecord> records, List<LogPosition> positions) {
        synchronized (feed) {
            for (int i = 0; i < records.size(); i++) {
                feed(records.get(i), positions.get(i));
                if (positions.get(i).compareTo(lastFed) > 0) {
                    lastFed = positions.get(i);
                }
            }
        }
    }

    /** Guarded by {@code feed}: whether a catalog write was fed since the last {@link #published}. */
    private boolean catalogFed;
    /** Guarded by {@code feed}: whether a change went on a pending list since the last {@link #published}. */
    private boolean queued;

    /**
     * Called by the shard after each publish, once reads at it are let through: a catalog write fed is a catalog
     * change only now, since {@link #refresh} reads the catalog at the applied watermark, and a refresh between the
     * feed and the publish would miss it.
     *
     * @return whether this step has work from the batch, so is to be woken (slice R plan §6.1)
     */
    boolean published() {
        synchronized (feed) {
            boolean work = queued || catalogFed;
            queued = false;
            if (catalogFed) {
                catalogFed = false;
                catalogChanged = true;
            }
            return work;
        }
    }

    /** One commit onto the pending lists. Under {@code feed}, or in the constructor. */
    private void feed(CommitRecord r, LogPosition pos) {
        for (CommitRecord.Write w : r.writes()) {
            if (w.objectId() == SystemObjects.TABLE) {
                catalogFed = true;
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
                catalogFed = true;
            } else {
                ArrayDeque<Change> q = pending.get(w.objectId());
                if (q != null) {
                    q.add(new Change(r.commitTs(), (Id) Keys.decode(w.key()).getLast(),
                            w.isTombstone() ? null : w.value(), pos));
                    queued = true;
                }
            }
        }
        if (r.commitTs().compareTo(fed) > 0) {
            fed = r.commitTs();
        }
    }

    /**
     * The first log segment a checkpoint may yet name as its catch-up's start: the one holding the oldest pending
     * change, or the latest commit fed. It never falls: changes are added at the end, and only later ones are fed.
     */
    private long pinnedSegment() {
        synchronized (feed) {
            long s = lastFed.segment();
            for (ArrayDeque<Change> q : pending.values()) {
                if (!q.isEmpty()) {
                    s = Math.min(s, q.peekFirst().pos().segment());
                }
            }
            return s;
        }
    }

    // ---- the step ----

    /**
     * One bounded unit of work: a catalog refresh, one load or build, a batch per index, or one checkpoint; answers
     * whether there was any.
     */
    boolean step() throws IOException {
        boolean work = false;
        if (catalogChanged) {
            catalogChanged = false;
            refresh();
            work = true;
        }
        for (TableIndex ti : indexes.values()) {
            if (!ti.ready) {
                if (!load(ti)) {
                    build(ti);
                }
                return true;
            }
        }
        if (!filesMatched) {
            filesMatched = true;
            work |= forgetFiles();
        }
        for (TableIndex ti : indexes.values()) {
            work |= drain(ti);
        }
        synchronized (feed) {
            for (Map.Entry<Integer, ArrayDeque<Change>> e : pending.entrySet()) {
                if (!indexes.containsKey(e.getKey()) && !e.getValue().isEmpty()) {
                    e.getValue().clear();                        // a space with no vector index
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
        long now = shard.settings.clock().nowMicros();
        CheckpointPolicy policy = shard.settings.checkpoints();
        for (TableIndex ti : indexes.values()) {
            if (ti.ready && !ti.fileless && (ti.saveDue || ti.unsaved >= policy.changes()
                    || ti.unsaved > 0 && now - ti.savedAtMicros >= policy.micros())) {
                checkpoint(ti);
                return true;                                      // one file a call
            }
        }
        return work;
    }

    /** Matches the indexes to the catalog: one per vector table whose space has indexes, rebuilt if they change. */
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
        if (filesMatched) {
            forgetFiles();
        }
    }

    /**
     * Drops from the manifest the files of indexes that are gone, so they hold back no log. Only once every index is
     * loaded or built: until then a file may still be the one an index is about to load.
     */
    private boolean forgetFiles() throws IOException {
        boolean any = false;
        for (IndexFile f : shard.store.indexFiles()) {
            if (!f.key().startsWith(FILE_KEY_PREFIX)) {
                continue;
            }
            int id;
            try {
                id = Integer.parseInt(f.key().substring(FILE_KEY_PREFIX.length()));
            } catch (NumberFormatException e) {
                id = -1;
            }
            TableIndex ti = indexes.get(id);
            if (ti == null || ti.fileless) {
                shard.store.switchIndexFile(f.key(), 0, null);
                any = true;
            }
        }
        return any;
    }

    /** An index's randomness: seeded by the space, the table, the kind and the metric, so a rebuild draws the same. */
    private static Counted entropy(TableIndex ti, String kind, ScoreMode metric) {
        return new Counted(Entropy.seeded(XxHash64.hash((ti.vectors.def().name() + ":" + kind + ":" + metric.text())
                .getBytes(StandardCharsets.UTF_8))));
    }

    /** The declared indexes there is a plugin for, in declaration order: the graphs an index has. */
    private List<Map.Entry<EmbeddingDef.VectorIndex, VectorIndexPlugin>> built(TableIndex ti) {
        List<Map.Entry<EmbeddingDef.VectorIndex, VectorIndexPlugin>> out = new ArrayList<>();
        for (EmbeddingDef.VectorIndex def : ti.space.indexes()) {
            shard.settings.vectorIndexes().get(def.kind()).ifPresent(p -> out.add(Map.entry(def, p)));
        }
        return out;
    }

    /**
     * Loads an index from the file the manifest names for it, if there is one and it is whole, of this format, and
     * of this declaration; drops the pending changes at or below its watermark, which it holds. False if it must be
     * built instead.
     */
    private boolean load(TableIndex ti) {
        IndexFile f = null;
        for (IndexFile x : shard.store.indexFiles()) {
            if (x.key().equals(ti.fileKey())) {
                f = x;
            }
        }
        if (f == null) {
            return false;
        }
        IndexFileFormat.Read file;
        Map<ScoreMode, NearestIndex> graphs = new LinkedHashMap<>();
        Map<ScoreMode, Counted> entropies = new HashMap<>();
        try {
            file = IndexFileFormat.read(shard.store.readIndexFile(f.number()));
            if (!file.table().equals(ti.vectors.def().name())) {
                return false;
            }
            List<Map.Entry<EmbeddingDef.VectorIndex, VectorIndexPlugin>> built = built(ti);
            if (file.graphs().size() != built.size()) {
                return false;
            }
            for (int i = 0; i < built.size(); i++) {
                EmbeddingDef.VectorIndex def = built.get(i).getKey();
                IndexFileFormat.Graph g = file.graphs().get(i);
                if (!g.index().equals(def)) {
                    return false;
                }
                Counted entropy = entropy(ti, def.kind(), def.metric());
                for (long d = 0; d < g.draws(); d++) {
                    entropy.nextLong();
                }
                java.io.DataInputStream in = new java.io.DataInputStream(new java.io.ByteArrayInputStream(g.payload()));
                NearestIndex index = built.get(i).getValue().read(ti.space, def, entropy, in);
                if (in.available() != 0) {
                    return false;                                 // bytes the plugin did not read
                }
                graphs.put(def.metric(), index);
                entropies.put(def.metric(), entropy);
            }
        } catch (IOException | RuntimeException damaged) {
            return false;                                         // missing, damaged or another format: rebuilt
        }
        ti.lock.writeLock().lock();
        try {
            ti.graphs.clear();
            ti.graphs.putAll(graphs);
            ti.entropies.clear();
            ti.entropies.putAll(entropies);
            Timestamp w = file.watermark();
            synchronized (feed) {
                ArrayDeque<Change> q = pending.get(ti.objectId);
                if (q != null) {
                    q.removeIf(ch -> ch.ts().compareTo(w) <= 0);
                }
            }
            ti.builtAt = file.builtAt();
            ti.watermark = w;
            ti.unsaved = 0;
            ti.savedAtMicros = shard.settings.clock().nowMicros();
            ti.saveDue = false;
            ti.ready = true;
            loads.incrementAndGet();
        } finally {
            ti.lock.writeLock().unlock();
        }
        return true;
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
            ti.entropies.clear();
            for (Map.Entry<EmbeddingDef.VectorIndex, VectorIndexPlugin> e : built(ti)) {
                EmbeddingDef.VectorIndex def = e.getKey();
                Counted entropy = entropy(ti, def.kind(), def.metric());
                NearestIndex index = e.getValue().create(ti.space, def, entropy);
                index.load(versions);
                ti.graphs.put(def.metric(), index);
                ti.entropies.put(def.metric(), entropy);
            }
            synchronized (feed) {
                ArrayDeque<Change> q = pending.get(ti.objectId);
                if (q != null) {
                    q.removeIf(ch -> ch.ts().compareTo(b) <= 0);
                }
            }
            ti.builtAt = b;
            ti.watermark = b;
            ti.unsaved = 0;
            ti.saveDue = true;
            ti.ready = true;
            builds.incrementAndGet();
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
            ti.unsaved += batch.size();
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
                    Counted entropy = entropy(ti, kind, e.getKey());
                    e.setValue(e.getValue().rebuilt(horizon, entropy));
                    ti.entropies.put(e.getKey(), entropy);
                }
            }
            if (horizon.compareTo(ti.builtAt) > 0) {
                ti.builtAt = horizon;
            }
            ti.saveDue = true;
        } finally {
            ti.lock.writeLock().unlock();
        }
    }

    /**
     * Writes the index to a new file and names it in the manifest, with its catch-up starting at the oldest pending
     * change or the latest commit fed, whichever is earlier: every change above its watermark is logged there or
     * later. The step is the only writer of the graphs, so a read lock lets searches go on meanwhile.
     */
    private void checkpoint(TableIndex ti) throws IOException {
        List<IndexFileFormat.Graph> graphs = new ArrayList<>();
        Timestamp builtAt;
        Timestamp w;
        LogPosition hold;
        ti.lock.readLock().lock();
        try {
            builtAt = ti.builtAt;
            w = ti.watermark;
            synchronized (feed) {
                hold = lastFed;
                ArrayDeque<Change> q = pending.get(ti.objectId);
                if (q != null && !q.isEmpty() && q.peekFirst().pos().compareTo(hold) < 0) {
                    hold = q.peekFirst().pos();
                }
            }
            List<Map.Entry<EmbeddingDef.VectorIndex, VectorIndexPlugin>> built = built(ti);
            for (Map.Entry<EmbeddingDef.VectorIndex, VectorIndexPlugin> e : built) {
                EmbeddingDef.VectorIndex def = e.getKey();
                java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
                java.io.DataOutputStream out = new java.io.DataOutputStream(bytes);
                if (!ti.graphs.get(def.metric()).save(out)) {
                    ti.fileless = true;                           // rebuilt on every open instead
                    ti.saveDue = false;
                    return;
                }
                out.flush();
                graphs.add(new IndexFileFormat.Graph(def, ti.entropies.get(def.metric()).draws, bytes.toByteArray()));
            }
        } finally {
            ti.lock.readLock().unlock();
        }
        byte[] file = IndexFileFormat.write(new IndexFileFormat.Read(ti.vectors.def().name(), builtAt, w, graphs));
        long n = shard.store.writeIndexFile(file);
        shard.store.switchIndexFile(ti.fileKey(), n, hold);
        ti.unsaved = 0;
        ti.saveDue = false;
        ti.savedAtMicros = shard.settings.clock().nowMicros();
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
            return new Hits(f.ids(), Set.copyOf(tail), f.unplaced(), f.visited(), f.exhausted());
        } finally {
            ti.lock.readLock().unlock();
        }
    }

    /** The watermark of the index over {@code vectors}, for tests; null if it has none ready. */
    public Timestamp watermark(Catalog.Table vectors) {
        TableIndex ti = indexes.get(vectors.id());
        return ti == null || !ti.ready ? null : ti.watermark;
    }

    /** How many indexes were loaded from their files since open. For tests. */
    public int loads() {
        return loads.get();
    }

    /** How many indexes were built from their rows since open. For tests. */
    public int builds() {
        return builds.get();
    }

    /**
     * Whether every index the catalog names is ready and has its file: no catalog change waits for a refresh, and no
     * index waits for the checkpoint its build or rebuild is owed. An index closed before that is built again on the
     * next open, not loaded. For tests that restart a shard to see its indexes come back from their files: the step
     * that writes the file may come a frame after the build, on a daemon (slice R plan W3).
     */
    public boolean saved() {
        if (catalogChanged) {
            return false;
        }
        for (TableIndex ti : indexes.values()) {
            ti.lock.readLock().lock();
            try {
                if (!ti.ready || ti.saveDue && !ti.fileless) {
                    return false;
                }
            } finally {
                ti.lock.readLock().unlock();
            }
        }
        return true;
    }

    /**
     * The entities and elements the {@code metric} HNSW graph of space {@code key} over {@code table} holds as
     * visible at {@code at}, once it is ready and has taken every pending change; null before that. For tests.
     */
    public Map<Id, float[]> visible(String key, String table, ScoreMode metric, Timestamp at) {
        String name = EmbeddingDef.STORAGE_PREFIX + key + ":" + table;
        for (TableIndex ti : indexes.values()) {
            if (!ti.vectors.def().name().equals(name) || !ti.ready) {
                continue;
            }
            synchronized (feed) {
                ArrayDeque<Change> q = pending.get(ti.objectId);
                if (q != null && !q.isEmpty()) {
                    return null;
                }
            }
            ti.lock.readLock().lock();
            try {
                return ti.graphs.get(metric) instanceof dev.vexelray.knowledge.vector.HnswGraph g ? g.visible(at)
                        : null;
            } finally {
                ti.lock.readLock().unlock();
            }
        }
        return null;
    }
}
