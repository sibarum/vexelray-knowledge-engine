package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.NotLeader;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.index.SecondaryIndex;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Online index and check builds (slice 2 plan §7.7), as a step, owning no thread. A schema change has already added the
 * index or check to its table as <em>building</em>, so every commit after it maintains the index and enforces the
 * check. For each one the catalog says is building, the builder:
 *
 * <ol>
 *   <li>takes a snapshot B at or after that change, and holds it against GC;</li>
 *   <li>for an index, <b>backfills</b>: scans the table at B in key order, a batch per step, and writes each batch's
 *       entries stamped B through the sequencer ({@link Sequencer#backfill}), with its progress in a {@code $build}
 *       row in the same force, from which it resumes after a crash. Entries for row versions after B are their own
 *       commits' ({@code proofs/KnowledgeProofs/Backfill.lean}, {@code backfill_exact});</li>
 *   <li>for a check, checks the rows at B the same way; rows written after B were checked by their commits;</li>
 *   <li>for a unique index, <b>validates</b>: once the last batch is applied, scans the whole index for two live
 *       entries with the same values. Commits judged after that batch was applied checked themselves against the
 *       complete index; the scan sees every commit judged before it;</li>
 *   <li><b>publishes</b> it, or on a failure drops it, in a schema change of its own, and deletes the {@code $build}
 *       row. Only then may the index be read: no read below its publication reads it
 *       ({@code early_publish_misses} shows why).</li>
 * </ol>
 *
 * Any B at or after the change that made it building will do: every commit after that change maintains the index. So a
 * build with no {@code $build} row yet, after a crash, simply starts again with a new B.
 */
final class IndexBuilder {

    /** Rows per step. */
    static final int BATCH = 256;

    /** The {@code $build} row's format. */
    private static final int FORMAT = 1;

    private enum Phase { SCAN, VALIDATE, FINISH, FINISHING }

    /** One build in progress. */
    private static final class Build {
        final int table;
        final String name;
        final Timestamp at;
        byte[] cursor;
        Phase phase = Phase.SCAN;
        String failure;
        CompletableFuture<?> pending;

        Build(int table, String name, Timestamp at, byte[] cursor) {
            this.table = table;
            this.name = name;
            this.at = at;
            this.cursor = cursor;
        }
    }

    private final Shard shard;
    private final Leader leader;
    private boolean stopped;
    private final Map<String, Build> builds = new LinkedHashMap<>();
    private final Map<String, List<CompletableFuture<String>>> waiting = new HashMap<>();

    IndexBuilder(Shard shard, Leader leader) {
        this.shard = shard;
        this.leader = leader;
    }

    /**
     * Builds nothing more, and holds no snapshot: the next leader picks the builds up from their {@code $build} rows.
     * Whoever waits for one is told to look there.
     */
    synchronized void stop() {
        stopped = true;
        builds.values().forEach(b -> shard.closed(b.at));
        builds.clear();
        waiting.values().forEach(fs -> fs.forEach(f -> f.completeExceptionally(
                new NotLeader("the build goes on at the replica that leads", true))));
        waiting.clear();
    }

    private static String id(int table, String name) {
        return table + "/" + name;
    }

    /**
     * The result of the build of {@code name} on table {@code table}, once it finishes: {@code null} if published,
     * else the constraint the rows broke. Ask before making the change that starts it.
     */
    synchronized CompletableFuture<String> expect(int table, String name) {
        CompletableFuture<String> f = new CompletableFuture<>();
        waiting.computeIfAbsent(id(table, name), k -> new ArrayList<>()).add(f);
        return f;
    }

    /** Forgets {@link #expect}ed results, when the change that would start the builds did not commit. */
    synchronized void forget(List<CompletableFuture<String>> results) {
        for (List<CompletableFuture<String>> fs : waiting.values()) {
            fs.removeAll(results);
        }
    }

    /** Resumes the builds whose {@code $build} rows survived a restart, holding their snapshots against GC. */
    synchronized void recover() throws IOException {
        try (VersionStore.Cursor c = shard.store.scan(SystemObjects.BUILD, new byte[0], null, Timestamp.MAX)) {
            while (c.next()) {
                try {
                    List<Object> key = Keys.decode(c.key());
                    ByteReader in = new ByteReader(c.value());
                    long format = Varint.read(in);
                    if (format != FORMAT) {
                        throw new StoreCorruptedException("a $build row has format " + format);
                    }
                    Timestamp at = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
                    byte[] cursor = in.readBytes(Varint.readLength(in, in.remaining()));
                    Build b = new Build((Integer) key.get(0), (String) key.get(1), at,
                            cursor.length == 0 ? null : cursor);
                    builds.put(id(b.table, b.name), b);
                    shard.opened(at);
                } catch (MalformedException | ClassCastException | IndexOutOfBoundsException e) {
                    throw new StoreCorruptedException("a $build row: " + e.getMessage());
                }
            }
        }
    }

    /**
     * Whether this step waits for the applied watermark: it was refused a read, or a commit wrote the catalog, so a
     * build may have been registered there that it can see only once the commit is readable. The shard wakes it
     * after each publish while this holds.     */
    volatile boolean awaitingRead;

    /** Whether every build waits for a priority transaction to end; the shard wakes this step after each publish. */
    volatile boolean awaitingClaims;

    /** {@code pending}, which this step waits for, waking it once complete. */
    private <T> CompletableFuture<T> woken(CompletableFuture<T> pending) {
        pending.whenComplete((x, e) -> shard.wakeup.wake(Step.BUILDER));
        return pending;
    }

    private static byte[] buildKey(int table, String name) {
        return Keys.encode(List.of(ColumnType.INT4, ColumnType.TEXT), List.of(table, name));
    }

    private static byte[] progress(Timestamp at, byte[] cursor) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, FORMAT);
        out.writeBytes(at.toBytes());
        Varint.write(out, cursor.length);
        out.writeBytes(cursor);
        return out.toByteArray();
    }

    /**
     * Advances one build by one batch or one phase.
     *
     * @return whether there was anything to do
     */
    synchronized boolean step() throws IOException {
        if (stopped) {
            return false;
        }
        // Cleared before the clock is read: a catalog commit applied after this sets it again, and one applied before
        // is below now, so it is either read or refuses the read. Set before the second check: a publish that lets the
        // read through after that failed finds it set. Either way this step is woken again (slice R plan §6.1).
        awaitingRead = false;
        Timestamp now = shard.hlc.now();
        if (!leader.sequencer.canRead(now)) {
            awaitingRead = true;
            if (!leader.sequencer.canRead(now)) {
                return false;
            }
        }
        Catalog.Schema s = shard.catalog.at(now);
        for (Catalog.Table t : s.byId().values()) {
            for (String name : t.building()) {
                if (!builds.containsKey(id(t.id(), name))) {
                    Timestamp at = start(t, now);
                    if (at != null) {
                        builds.put(id(t.id(), name), new Build(t.id(), name, at, null));
                        shard.opened(at);
                    }
                }
            }
        }
        for (Iterator<Build> it = builds.values().iterator(); it.hasNext(); ) {
            Build b = it.next();
            Catalog.Table t = s.byId().get(b.table);
            if (b.phase != Phase.FINISHING && (t == null || !t.isBuilding(b.name))) {
                it.remove();                            // the table was dropped, or the build finished elsewhere
                shard.closed(b.at);
                complete(b, t == null ? "table " + b.table + " was dropped" : null);
            }
        }
        if (builds.isEmpty()) {
            return false;               // none, or one that waits to start
        }
        awaitingClaims = true;          // before the check, as above: a release after it wakes this step
        for (Build b : builds.values()) {
            if (!blocked(b, s)) {
                awaitingClaims = false;
                return advance(b, s, now);
            }
        }
        return false;
    }

    /**
     * The snapshot B of a new build on {@code t}: when the table's definition last changed. The entries are stamped B,
     * and a later B could be above the snapshot of a priority transaction that began after the change: its commit
     * would then conflict with an entry of a row it had claimed. One that began before the change cannot write the
     * table, since it can no longer hold its definition.
     *
     * <p>Versions as old as that may be gone if the build starts long after, as it can after a crash. Then B is now,
     * once no priority transaction is open.
     *
     * @return B, or {@code null} to look again when one has ended
     */
    private Timestamp start(Catalog.Table t, Timestamp now) throws IOException {
        Timestamp changed = shard.store.newestTimestamp(SystemObjects.TABLE, t.catalogKey());
        if (changed != null && changed.isAfter(now.plusMicros(-shard.settings.retentionMicros() / 2))) {
            return Timestamp.min(changed, now);
        }
        awaitingClaims = true;
        if (!leader.priorities.list().isEmpty()) {
            return null;
        }
        awaitingClaims = false;
        return now;
    }

    /**
     * Whether {@code b} has only its publication left, and a priority transaction holds its table's definition (slice 6
     * plan §6.2): the commit would be refused until that ends, so the build waits, and others go on.
     */
    private boolean blocked(Build b, Catalog.Schema s) {
        return b.phase == Phase.FINISH && leader.sequencer.claimed(0, List.of(
                CommitRecord.Write.delete(SystemObjects.TABLE, s.byId().get(b.table).catalogKey()))) != null;
    }

    private boolean advance(Build b, Catalog.Schema s, Timestamp now) throws IOException {
        if (b.pending != null) {
            if (!b.pending.isDone()) {
                return false;
            }
            Object result;
            try {
                result = b.pending.join();
            } catch (RuntimeException e) {
                throw new IOException("an online build of " + b.name + " failed", e);
            }
            b.pending = null;
            if (b.phase == Phase.FINISHING) {
                if (((Outcome) result).committed()) {
                    builds.remove(id(b.table, b.name));
                    shard.closed(b.at);
                    complete(b, b.failure);
                } else {
                    b.phase = Phase.FINISH;             // a concurrent schema change: try again
                }
                return true;
            }
        }
        Catalog.Table t = s.byId().get(b.table);
        SecondaryIndex index = shard.indexes(t).stream().filter(i -> i.def().name().equals(b.name)).findFirst()
                .orElse(null);
        switch (b.phase) {
            case SCAN -> scan(b, t, index);
            case VALIDATE -> {
                if (index != null && index.def().unique()) {
                    b.failure = duplicate(index, t);
                }
                b.phase = Phase.FINISH;
            }
            case FINISH -> finish(b, t, now);
            case FINISHING -> throw new IllegalStateException("finishing without a commit");
        }
        return true;
    }

    /** One batch of the scan at B: entries for an index, a check of the rows for a check. */
    private void scan(Build b, Catalog.Table t, SecondaryIndex index) throws IOException {
        List<Map.Entry<Id, Row>> rows = new ArrayList<>();
        byte[] last = null;
        byte[] from = b.cursor == null ? new byte[0] : Arrays.copyOf(b.cursor, b.cursor.length + 1);
        try (VersionStore.Cursor c = shard.store.scan(t.id(), from, null, b.at)) {
            while (rows.size() < BATCH && c.next()) {
                last = c.key();
                try {
                    rows.add(Map.entry((Id) Keys.decode(last).getLast(), RowCodec.decode(t.def().types(), c.value())));
                } catch (MalformedException e) {
                    throw new StoreCorruptedException("a row of " + t.def().name() + ": " + e.getMessage());
                }
            }
        }
        boolean done = rows.size() < BATCH;
        if (index != null) {
            if (!rows.isEmpty()) {
                b.cursor = last;
                CommitRecord.Write row = new CommitRecord.Write(SystemObjects.BUILD, buildKey(b.table, b.name),
                        progress(b.at, last));
                b.pending = woken(leader.sequencer.backfill(index.rebuild(rows.iterator()), b.at, row));
            }
            b.phase = done ? Phase.VALIDATE : Phase.SCAN;
            return;
        }
        Shard.NamedCheck check = shard.checks(t).stream().filter(k -> k.name().equals(b.name)).findFirst()
                .orElseThrow(() -> new IllegalStateException("no index or check " + b.name + " on " + t.def().name()));
        for (Map.Entry<Id, Row> r : rows) {
            if (check.check().violated((source, column) -> r.getValue().get(t.def().columnIndex(column)))) {
                b.failure = "check " + t.def().name() + "." + b.name + " fails for " + r.getKey();
                b.phase = Phase.FINISH;
                return;
            }
        }
        b.cursor = last == null ? b.cursor : last;
        b.phase = done ? Phase.FINISH : Phase.SCAN;
    }

    /** Two live entries of a unique index with the same values, none null, described; {@code null} if none. */
    private String duplicate(SecondaryIndex index, Catalog.Table t) throws IOException {
        int idLength = Keys.encode(List.of(ColumnType.ID), List.of(Id.of(0, 0, 0, 0))).length;
        byte[] previous = null;
        try (VersionStore.Cursor c = shard.store.scan(index.objectId(), new byte[0], null, Timestamp.MAX)) {
            while (c.next()) {
                byte[] key = c.key();
                byte[] values = Arrays.copyOf(key, key.length - idLength);
                if (Keys.decode(values).contains(null)) {
                    continue;
                }
                if (previous != null && Arrays.equals(previous, values)) {
                    return "unique index " + index.def().name() + " " + Keys.decode(values)
                            + " is not unique in the rows of " + t.def().name();
                }
                previous = values;
            }
        }
        return null;
    }

    /** Publishes the index or check, or drops it after a failure, and deletes the {@code $build} row. */
    private void finish(Build b, Catalog.Table t, Timestamp now) {
        List<String> building = new ArrayList<>(t.building());
        building.remove(b.name);
        Catalog.Table next;
        if (b.failure == null) {
            next = t.changed(t.def(), t.indexIds(), building);
        } else {
            var def = t.def().without(b.name);
            List<Integer> ids = new ArrayList<>();
            for (IndexDef i : def.allIndexes()) {
                ids.add(t.indexId(i.name()));
            }
            next = t.changed(def, ids, building);
        }
        List<CommitRecord.Write> writes = List.of(
                new CommitRecord.Write(SystemObjects.TABLE, t.catalogKey(), Catalog.encode(next)),
                CommitRecord.Write.delete(SystemObjects.BUILD, buildKey(b.table, b.name)));
        b.pending = woken(leader.sequencer.submit(new CommitRequest(shard.nextTxnId(), null, now, shard.hlc.current(),
                false, false, writes, List.of(), List.of(), List.of())));
        b.phase = Phase.FINISHING;
    }

    private void complete(Build b, String failure) {
        List<CompletableFuture<String>> fs = waiting.remove(id(b.table, b.name));
        if (fs != null) {
            for (CompletableFuture<String> f : fs) {
                f.complete(failure);
            }
        }
    }
}
