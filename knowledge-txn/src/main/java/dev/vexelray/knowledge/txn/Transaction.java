package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Isolation;

import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.Extension;
import dev.vexelray.knowledge.api.entity.ExtensionType;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.index.SecondaryIndex;
import dev.vexelray.knowledge.index.UniqueCheck;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/**
 * A transaction (slice 1 plan §7.5). Reads wait for the commits in flight that write what they read, are recorded in the
 * timestamp cache and the read set, and see the transaction's own writes. Writes are buffered, last write to a row
 * wins, and handed to the sequencer at commit with the catalog rows of the tables written as guards, so a concurrent
 * schema change to one refuses the commit. {@code NOT NULL} and types are checked at write time.
 *
 * <p><b>Indexes</b> (§7.6) are maintained here: a row write also writes the index entries it changes, computed from
 * the row as it was at the snapshot (or as this transaction last wrote it). If the row changed after the snapshot the
 * row write conflicts, so the entries are right for every commit that is accepted. Unique indexes are checked by the
 * sequencer, against the latest state.
 *
 * <p><b>References</b> (slice 2 plan §7.4). A reference's classifier is checked at write time. Deleting a row applies
 * the {@code CASCADE} and {@code SET_NULL} rules of the references to it at once, through their reverse indexes. The
 * rest waits for commit, when the transaction's writes are final, so entities may be written in any order: every
 * reference in a row it writes must name a row that exists in its own view, and that row's key becomes a <em>key
 * guard</em>; every row it deletes must have no referrer left in its view, and the reverse-index range of each
 * reference to its table becomes a <em>range guard</em>. The sequencer refuses the commit if anything was written
 * under a guard after the snapshot. This is the well-formedness {@code proofs/KnowledgeProofs/References.lean}
 * assumes of each commit, from which no committed state has a dangling reference. Check constraints are evaluated
 * at commit on the final rows too.
 *
 * <p><b>Storage keys</b> (slice 2 plan §7.6). A row's storage key is its ID, except in two kinds of table. A row of a
 * hierarchical table is keyed by its parent's storage key followed by its own ID, so a subtree is one range per table,
 * and the table's ID index maps each ID to that key; a row is found by ID through it. A row of an extension table is
 * keyed by its base entity's storage key. A row is identified by table and ID everywhere else: in indexes, in
 * references, in the rows this transaction has written.
 */
final class Transaction implements Txn {

    private static final List<ColumnType> ID = List.of(ColumnType.ID);

    /** A row this transaction has written, as it now stands. */
    private record Written(Catalog.Table table, Id id, Row row) {
    }

    private final Shard shard;
    /** The leader it began at, and ends with. */
    private final Leader leader;
    private final TxnOptions options;
    private final Timestamp begun;
    private Timestamp statement;
    private Timestamp firstWrite;
    private Catalog.Schema schema;
    private Timestamp schemaAt;
    private final Map<CommitRequest.ObjectKey, CommitRecord.Write> writes = new LinkedHashMap<>();
    private final Map<CommitRequest.ObjectKey, Written> rows = new LinkedHashMap<>();
    /** Each row written, as it was before this transaction first wrote it: {@code null} if it did not exist. */
    private final Map<CommitRequest.ObjectKey, Row> origins = new java.util.HashMap<>();
    private final Map<Integer, byte[]> guards = new LinkedHashMap<>();
    private final List<CommitRequest.ReadItem> reads = new ArrayList<>();
    /** What this priority transaction is known by; {@code null} for any other. */
    private final Priorities.Open priority;
    private boolean refusedAtCommit;
    /** The vectors it writes on condition of their entity's sources, and the entities of those that failed it. */
    private final List<Conditional> conditional = new ArrayList<>();
    private final List<String> stale = new ArrayList<>();
    /** About how large the commit's log record would be. */
    private long bytes;
    /** What takes back the write call being made, in the order done; what it writes; what it must hold. */
    private final List<Runnable> undo = new ArrayList<>();
    private final List<CommitRecord.Write> staged = new ArrayList<>();
    private final List<ClaimRequest.Want> holds = new ArrayList<>();
    private boolean finished;
    private boolean firstStatement = true;
    /** The role it acts as (M6), and what that role may do at the statement's snapshot; none for {@code $owner}. */
    private final String role;
    private Access access;
    private Timestamp accessAt;

    /**
     * A transaction acting as {@code role} (M6 plan §6.4): its reads and writes are checked against the role's grants at
     * each statement's snapshot, which is the transaction's own under {@code SNAPSHOT} (A-15).
     *
     * @param priority what a priority transaction is known by, or {@code null} for any other
     */
    Transaction(Shard shard, Leader leader, TxnOptions options, Timestamp snapshot, String role,
                Priorities.Open priority) {
        this.shard = shard;
        this.leader = leader;
        this.options = options;
        this.begun = snapshot;
        this.statement = snapshot;
        this.role = role;
        this.priority = priority;
        if (!role.equals(Role.OWNER)) {
            access(snapshot);                   // refuses a role that does not exist, before anything is opened
        }
        if (priority == null) {
            shard.opened(snapshot);
        } else {
            leader.priorities.reads(priority, snapshot);
        }
    }

    /**
     * Leaves a write of a claimed row to be refused by its commit, and answers this: for a micro-commit, whose sender
     * may be sending again one that was decided already, and is owed that outcome.
     */
    Transaction refusedAtCommit() {
        refusedAtCommit = true;
        return this;
    }

    /** What this priority transaction is known by, or -1 for any other. */
    long priority() {
        return priority == null ? -1 : priority.id;
    }

    // ---- changes: each write call's, all or none, and a priority transaction's claims (slice 6 plan §6.2) ----

    /**
     * Makes one write call's changes. If it throws, the transaction is as it was before the call. Once the changes are
     * made, a priority transaction claims what they need; any other is refused here if someone has claimed a row.
     */
    private <R> R changing(java.util.function.Supplier<R> change) {
        long before = bytes;
        Timestamp first = firstWrite;
        try {
            R result = change.get();
            settle();
            return result;
        } catch (RuntimeException | Error e) {
            for (int i = undo.size() - 1; i >= 0; i--) {
                undo.get(i).run();
            }
            bytes = before;
            firstWrite = first;
            throw e;
        } finally {
            undo.clear();
            staged.clear();
            holds.clear();
        }
    }

    private void changing(Runnable change) {
        changing(() -> {
            change.run();
            return null;
        });
    }

    private <K, V> V set(Map<K, V> map, K key, V value) {
        boolean had = map.containsKey(key);
        V old = map.put(key, value);
        undo.add(() -> {
            if (had) {
                map.put(key, old);
            } else {
                map.remove(key);
            }
        });
        return old;
    }

    /** A bound on what a write adds to its commit's log record: its key and value, and how each is framed. */
    private static long size(CommitRecord.Write w) {
        return 16L + w.keyLength() + w.valueLength();
    }

    /** What a commit's record holds beside its writes and its idempotency key, at most. */
    private static final int RECORD_OVERHEAD = 256;

    private void settle() {
        long most = shard.settings.store().log().maxRecordBytes() - RECORD_OVERHEAD;
        if (bytes > most) {
            String why = "it writes more than a commit holds, " + most + " bytes";
            if (priority != null) {
                leader.priorities.end(priority, why);
                throw new EngineException("the priority transaction has ended: " + why);
            }
            throw new EngineException("the transaction would write more than a commit holds, " + most + " bytes");
        }
        if (priority == null) {
            Outcome.Claimed claimed = refusedAtCommit ? null : leader.sequencer.claimed(0, staged);
            if (claimed != null) {
                throw new WriteRefused(claimed);
            }
            return;
        }
        List<ClaimRequest.Want> wants = new ArrayList<>(holds);
        for (CommitRecord.Write w : staged) {
            wants.add(new ClaimRequest.Want(new CommitRequest.KeyRead(w.objectId(), w.key()), ClaimRequest.Kind.WRITE));
        }
        List<ClaimRequest.Want> more = leader.sequencer.uncovered(priority.id, wants);
        if (!more.isEmpty()) {
            Map<Integer, Catalog.Table> tables = schema(statement).byId();
            long claiming = more.stream().filter(w -> w.kind() == ClaimRequest.Kind.WRITE
                            && w.item() instanceof CommitRequest.KeyRead k && tables.containsKey(k.objectId()))
                    .map(w -> (CommitRequest.KeyRead) w.item())
                    .map(k -> new CommitRequest.ObjectKey(k.objectId(), k.key())).distinct().count();
            leader.priorities.budget(priority, claiming);
            if (leader.priorities.claim(priority, begun, more) instanceof ClaimRequest.Grant.Refused(Outcome why)) {
                throw new WriteRefused(why);
            }
            priority.rows += claiming;
        }
        priority.bytes = bytes;
    }

    private void hold(CommitRequest.ReadItem item) {
        holds.add(new ClaimRequest.Want(item, ClaimRequest.Kind.HOLD));
    }

    /**
     * What a priority transaction holds for a row it writes, so that no other commit can make its own fail (P-3): the
     * table's definition, the rows it references or extends, the values it has in unique indexes, and for a row it
     * deletes the references to it. The same that {@link #constraints} guards at commit. A held value cannot be taken
     * by another transaction, and was not since the snapshot; whether it is free is then what this transaction sees.
     */
    private void holds(Catalog.Table t, Id id, Row after, Timestamp at) {
        hold(new CommitRequest.KeyRead(SystemObjects.TABLE, t.catalogKey()));
        if (after == null) {
            for (Map.Entry<Catalog.Table, RefDef> e : schema(at).referencesTo(t.def().name())) {
                SecondaryIndex idx = reverseIndex(e.getKey(), e.getValue());
                SecondaryIndex.Bounds b = idx.bounds(KeyRange.equal(id));
                hold(new CommitRequest.RangeRead(idx.objectId(), b.from(), b.to()));
            }
            return;
        }
        for (RefDef r : t.def().references()) {
            if (after.get(t.def().columnIndex(r.column())) instanceof Id v) {
                holdRow(table(r.target(), at), v, at);
            }
        }
        if (t.def().extensionOf() != null) {
            holdRow(table(t.def().extensionOf(), at), id, at);
        }
        for (SecondaryIndex index : shard.indexes(t)) {
            index.uniqueCheck(id, after).ifPresent(u -> hold(
                    new CommitRequest.RangeRead(u.objectId(), u.prefix(), Keys.prefixEnd(u.prefix()))));
        }
    }

    private void holdRow(Catalog.Table t, Id id, Timestamp at) {
        byte[] key = rowKey(t, id, at);
        if (key != null) {
            hold(new CommitRequest.KeyRead(t.id(), key));
        }
    }

    /**
     * After reading: its leader still leads, and a priority transaction ended meanwhile no longer keeps the versions it
     * read from.
     */
    private void alive() {
        leader.check();
        if (priority != null) {
            leader.priorities.alive(priority);
        }
    }

    /** What its role may do at {@code at}; {@code null} for {@code $owner}, which may do everything (A-12). */
    private Access access(Timestamp at) {
        if (role.equals(Role.OWNER)) {
            return null;
        }
        if (access == null || !at.equals(accessAt)) {
            access = shard.access(role, at);
            accessAt = at;
        }
        return access;
    }

    /** Table {@code name} as its role sees it at {@code at}: absent if the role may not see it (A-20). */
    private Catalog.Table seen(String name, Timestamp at) {
        Catalog.Table t = table(name, at);
        Access a = access(at);
        if (a != null && !a.sees(name)) {
            throw new EngineException("no table " + name);
        }
        return t;
    }

    /** {@link #tableOf}, absent if its role may not see it. */
    private Catalog.Table seenOf(Id id, Timestamp at) {
        Catalog.Table t = tableOf(id, at);
        Access a = access(at);
        if (a != null && !a.sees(t.def().name())) {
            throw new EngineException("no table has classifier " + id.classifier() + ", as " + id + " does");
        }
        return t;
    }

    /**
     * Refuses a subtree of {@code t} under {@code ancestor} unless its role sees the ancestor's table and every
     * table between it and {@code t}: the path the subtree is found by, as the planner reads it (A-20).
     */
    private void ancestry(Catalog.Table t, Id ancestor, Timestamp at) {
        Access a = access(at);
        if (a == null) {
            return;
        }
        Catalog.Table above = a.visible().byId().get(ancestor.classifier());
        if (above == null || !a.visible().descends(t.def().name(), above.def().name())) {
            throw new EngineException(t.def().name() + " is not below " + (above == null ? ancestor
                    : above.def().name()) + " in a hierarchy");
        }
    }

    /** Refuses a whole-row read of {@code t} without {@code SELECT} on every column (A-5). */
    private void reads(Catalog.Table t, Timestamp at) {
        Access a = access(at);
        if (a != null) {
            a.require(Action.SELECT, t.def().name(), columns(t));
        }
    }

    /** Refuses {@code action} on the whole of {@code t} without a grant on it, or ownership. */
    private void requires(Action action, Catalog.Table t, Timestamp at) {
        Access a = access(at);
        if (a != null) {
            a.require(action, t.def().name(), List.of());
        }
    }

    /**
     * Refuses writing row {@code id} of {@code t} as {@code after} without the grant it needs: {@code INSERT} if the row
     * does not exist, and otherwise {@code UPDATE} on each column whose value changes, or on some column if none does.
     */
    private void writes(Catalog.Table t, Id id, Row after, Timestamp at) {
        Access a = access(at);
        if (a == null) {
            return;
        }
        byte[] key = rowKey(t, id, at);
        Row before = key == null ? null : rowAt(t, key, at);
        if (before == null) {
            a.require(Action.INSERT, t.def().name(), List.of());
            checked(a, t, Action.INSERT, after);
            return;
        }
        List<String> changed = new ArrayList<>();
        List<String> all = columns(t);
        for (int i = 0; i < all.size(); i++) {
            if (!java.util.Objects.equals(before.get(i), after.get(i))) {
                changed.add(all.get(i));
            }
        }
        if (changed.isEmpty() && all.stream().noneMatch(c -> a.may(Action.UPDATE, t.def().name(), c))) {
            throw a.denied("update " + a.authority(t.def().name()));
        }
        a.require(Action.UPDATE, t.def().name(), changed);
        if (!passes(t, id, before, Action.UPDATE, at)) {
            // Absent to the update, and not inserted over (A-7): an upsert of a missing row would write over it.
            throw new EngineException(t.def().name() + " " + id + " does not exist");
        }
        checked(a, t, Action.UPDATE, after);
    }

    // ---- row security (M6 plan §6.5) ----

    /**
     * Whether row {@code id} of {@code t}, {@code row}, passes its role's {@code USING} policies for {@code action}
     * at {@code at} (A-6). A row of a space's vector table passes as its entity's row does. Always, for a role that
     * bypasses row security, or a table without it.
     */
    private boolean passes(Catalog.Table t, Id id, Row row, Action action, Timestamp at) {
        Access a = access(at);
        if (a == null) {
            return true;
        }
        String name = t.def().name();
        String authority = a.authority(name);
        if (!authority.equals(name)) {
            Catalog.Table entity = table(authority, at);
            Row of = current(entity, id, at);
            return of != null && passes(entity, id, of, action, at);
        }
        java.util.function.Predicate<Row> test = a.using(name, action);
        return test == null || test.test(row);
    }

    /** {@code row} if its role may see it ({@code SELECT}'s policies), else {@code null}. */
    private Row seenRow(Catalog.Table t, Id id, Row row, Timestamp at) {
        return row == null || passes(t, id, row, Action.SELECT, at) ? row : null;
    }

    /** The rows of {@code rows} its role may see: the others are absent (A-7). */
    private List<Map.Entry<Id, Row>> seenRows(Catalog.Table t, List<Map.Entry<Id, Row>> rows, Timestamp at) {
        Access a = access(at);
        if (a == null || a.using(a.authority(t.def().name()), Action.SELECT) == null) {
            return rows;
        }
        List<Map.Entry<Id, Row>> out = new ArrayList<>(rows.size());
        for (Map.Entry<Id, Row> e : rows) {
            if (passes(t, e.getKey(), e.getValue(), Action.SELECT, at)) {
                out.add(e);
            }
        }
        return out;
    }

    /** Refuses {@code after}, the row an insert or update leaves, if it fails the action's {@code CHECK}s (A-6). */
    private static void checked(Access a, Catalog.Table t, Action action, Row after) {
        java.util.function.Predicate<Row> test = a.checking(t.def().name(), action);
        if (test != null && !test.test(after)) {
            throw a.denied(verb(action) + " this row " + (action == Action.INSERT ? "into " : "of ") + t.def().name()
                    + ": it fails the table's row policies");
        }
    }

    private static String verb(Action action) {
        return action == Action.INSERT ? "insert" : "leave";
    }

    /** Whether its role's {@code DELETE} reaches row {@code id} of {@code t}: one it may not reach is not there. */
    private boolean deletable(Catalog.Table t, Id id, Timestamp at) {
        Access a = access(at);
        if (a == null || a.using(t.def().name(), Action.DELETE) == null) {
            return true;
        }
        Row before = current(t, id, at);
        return before == null || passes(t, id, before, Action.DELETE, at);
    }

    private static List<String> columns(Catalog.Table t) {
        return t.def().columns().stream().map(dev.vexelray.knowledge.api.ColumnDef::name).toList();
    }

    @Override
    public Timestamp snapshot() {
        return statement;
    }

    /** The snapshot a statement reads at: the transaction's, or under READ COMMITTED a fresh one. */
    private Timestamp statement() {
        open();
        if (options.isolation() == Isolation.READ_COMMITTED && !firstStatement) {
            statement = shard.hlc.now();
        }
        firstStatement = false;
        return statement;
    }

    private Catalog.Schema schema(Timestamp at) {
        if (schema == null || !at.equals(schemaAt)) {
            schema = shard.schema(at);
            schemaAt = at;
        }
        return schema;
    }

    private Catalog.Table table(String name, Timestamp at) {
        return Shard.table(schema(at), name);
    }

    /** A table a client writes directly: not a system table, whose rows only the engine writes (a space's by embed). */
    private Catalog.Table writable(String name, Timestamp at) {
        Catalog.Table t = seen(name, at);
        if (t.def().isSystem()) {
            throw new EngineException("table " + name + " is the engine's; write vectors with embed and unembed");
        }
        return t;
    }

    /** The table whose rows have {@code id}'s classifier. */
    private Catalog.Table tableOf(Id id, Timestamp at) {
        Catalog.Table t = schema(at).byId().get(id.classifier());
        if (t == null) {
            throw new EngineException("no table has classifier " + id.classifier() + ", as " + id + " does");
        }
        return t;
    }

    // ---- storage keys ----

    /**
     * The storage key of row {@code id} of {@code t} in this transaction's view: its ID; for a hierarchical table what
     * its ID index says; for an extension, its base's key. {@code null} if a hierarchical row (or the base of an
     * extension row) does not exist.
     */
    private byte[] rowKey(Catalog.Table t, Id id, Timestamp at) {
        if (t.def().extensionOf() != null) {
            return rowKey(table(t.def().extensionOf(), at), id, at);
        }
        if (!t.def().hierarchical()) {
            return idKey(id);
        }
        return read(t.idIndexId(), idKey(id), at, t.def().name() + "'s ID index");
    }

    /** The storage key a row of {@code t} with ID {@code id} gets when it is first written as {@code row}. */
    private byte[] newKey(Catalog.Table t, Id id, Row row, Timestamp at) {
        if (t.def().extensionOf() != null) {
            byte[] key = rowKey(t, id, at);
            if (key == null) {
                throw new EngineException(t.def().extensionOf() + " " + id + ", which " + t.def().name()
                        + " extends, does not exist");
            }
            return key;
        }
        if (!t.def().hierarchical()) {
            return idKey(id);
        }
        RefDef p = t.def().parentRef();
        Id parent = (Id) row.get(t.def().columnIndex(p.column()));
        byte[] parentKey = rowKey(table(p.target(), at), parent, at);
        if (parentKey == null) {
            throw new EngineException("the parent of " + t.def().name() + " " + id + ", " + p.target() + " " + parent
                    + ", does not exist; write it first");
        }
        return concat(parentKey, idKey(id));
    }

    /** The value of {@code key} of object {@code objectId} in this transaction's view; {@code null} if none. */
    private byte[] read(int objectId, byte[] key, Timestamp at, String what) {
        CommitRecord.Write own = writes.get(new CommitRequest.ObjectKey(objectId, key));
        if (own != null) {
            return own.isTombstone() ? null : own.value();
        }
        CommitRequest.KeyRead read = new CommitRequest.KeyRead(objectId, key);
        shard.serve(read, at);
        reads.add(read);
        try {
            byte[] value = shard.store.get(objectId, key, at);
            alive();
            return value;
        } catch (IOException e) {
            throw new EngineException("reading " + what, e);
        }
    }

    /** The row of {@code t} stored under {@code key}, in this transaction's view; {@code null} if none. */
    private Row rowAt(Catalog.Table t, byte[] key, Timestamp at) {
        byte[] value = read(t.id(), key, at, t.def().name());
        return value == null ? null : decode(t, value);
    }

    // ---- writes ----

    @Override
    public Id insert(String table, Row row) {
        return changing(() -> inserting(table, row));
    }

    private Id inserting(String table, Row row) {
        Timestamp at = statement();
        Catalog.Table t = writable(table, at);
        requires(Action.INSERT, t, at);
        check(t, row, at);
        if (access(at) != null) {
            checked(access(at), t, Action.INSERT, row);
        }
        if (t.def().extensionOf() != null) {
            throw new EngineException(table + " is an extension: promote its base, or update it by the base's ID");
        }
        Id id = leader.generator.next(t.id());
        writeRow(t, id, null, newKey(t, id, row, at), null, row, at);   // a fresh ID: no row before it
        return id;
    }

    @Override
    public void update(String table, Id id, Row row) {
        changing(() -> updating(table, id, row));
    }

    private void updating(String table, Id id, Row row) {
        Timestamp at = statement();
        Catalog.Table t = writable(table, at);
        check(t, row, at);
        writes(t, id, row, at);
        upsert(t, id, row, at);
    }

    /** Writes row {@code id} of {@code t}, whether or not it exists. A hierarchical row keeps its parent. */
    private void upsert(Catalog.Table t, Id id, Row row, Timestamp at) {
        byte[] key = rowKey(t, id, at);
        Row before = key == null ? null : rowAt(t, key, at);
        if (before == null) {
            writeRow(t, id, key, newKey(t, id, row, at), null, row, at);
            return;
        }
        if (t.def().hierarchical()) {
            int p = t.def().columnIndex(t.def().parent());
            if (!before.get(p).equals(row.get(p))) {
                throw new EngineException(t.def().name() + " " + id + " would change its parent; use reparent");
            }
        }
        writeRow(t, id, key, key, before, row, at);
    }

    @Override
    public void delete(String table, Id id) {
        changing(() -> deleting(table, id));
    }

    private void deleting(String table, Id id) {
        Timestamp at = statement();
        Catalog.Table t = writable(table, at);
        requires(Action.DELETE, t, at);
        if (deletable(t, id, at)) {
            deleteRow(t, id, at);
        }
    }

    /** Checks a row's types, {@code NOT NULL} and its references' classifiers. */
    private void check(Catalog.Table t, Row row, Timestamp at) {
        try {
            t.def().check(row);
        } catch (IllegalArgumentException e) {
            throw new EngineException(e.getMessage(), e);
        }
        for (RefDef r : t.def().references()) {
            if (row.get(t.def().columnIndex(r.column())) instanceof Id v) {
                Catalog.Table target = table(r.target(), at);
                if (v.classifier() != target.id()) {
                    throw new EngineException(t.def().name() + "." + r.column() + " references " + r.target()
                            + ", whose classifier is " + target.id() + ", but " + v + " has classifier "
                            + v.classifier());
                }
            }
        }
    }

    /**
     * Writes row {@code id} of {@code t} from {@code before}, stored under {@code oldKey}, to {@code after}, stored under
     * {@code newKey}; either side may be {@code null} for none. Writes the index entries that change, and the ID index
     * entry of a hierarchical row whose key changes.
     */
    private void writeRow(Catalog.Table t, Id id, byte[] oldKey, byte[] newKey, Row before, Row after, Timestamp at) {
        if (oldKey != null && (newKey == null || !Arrays.equals(oldKey, newKey))) {
            buffer(CommitRecord.Write.delete(t.id(), oldKey));
        }
        if (newKey != null && after != null) {
            buffer(new CommitRecord.Write(t.id(), newKey, RowCodec.encode(t.def().types(), after)));
        }
        for (SecondaryIndex index : shard.indexes(t)) {
            for (CommitRecord.Write w : index.changes(id, before, after)) {
                buffer(w);
            }
        }
        if (t.def().hierarchical()) {
            if (after == null) {
                buffer(CommitRecord.Write.delete(t.idIndexId(), idKey(id)));
            } else if (oldKey == null || !Arrays.equals(oldKey, newKey)) {
                buffer(new CommitRecord.Write(t.idIndexId(), idKey(id), newKey));
            }
        }
        CommitRequest.ObjectKey written = new CommitRequest.ObjectKey(t.id(), idKey(id));
        if (!origins.containsKey(written)) {
            set(origins, written, before);
        }
        set(rows, written, new Written(t, id, after));
        if (!guards.containsKey(t.id())) {
            set(guards, t.id(), t.catalogKey());
        }
        if (priority != null) {
            holds(t, id, after, at);
        }
        if (firstWrite == null) {
            firstWrite = at;
        }
    }

    /**
     * Deletes row {@code id} of {@code t}, its extensions, and applies the {@code CASCADE} and {@code SET_NULL} rules of
     * the references to it, recursively; a child in a hierarchy is a referrer through its parent reference.
     * {@code RESTRICT} is checked at commit, against the final writes.
     */
    private void deleteRow(Catalog.Table t, Id id, Timestamp at) {
        byte[] key = rowKey(t, id, at);
        if (key != null) {
            deleteAt(t, id, key, at);
        }
    }

    private void deleteAt(Catalog.Table t, Id id, byte[] key, Timestamp at) {
        Row before = rowAt(t, key, at);
        writeRow(t, id, key, null, before, null, at);
        // Every extension row goes, written even when there is none, so a concurrent promote conflicts.
        for (Catalog.Table x : schema(at).extensionsOf(t.def().name())) {
            deleteAt(x, id, key, at);
        }
        if (before == null) {
            return;                                     // nothing was there, so nothing refers to it
        }
        for (Map.Entry<Catalog.Table, RefDef> e : schema(at).referencesTo(t.def().name())) {
            Catalog.Table referrer = e.getKey();
            RefDef r = e.getValue();
            if (r.onDelete() == DeleteRule.RESTRICT) {
                continue;
            }
            for (Id rid : referrers(referrer, r, id, at)) {
                if (r.onDelete() == DeleteRule.CASCADE) {
                    deleteRow(referrer, rid, at);
                } else {
                    byte[] rk = rowKey(referrer, rid, at);
                    Row row = rk == null ? null : rowAt(referrer, rk, at);
                    if (row != null) {
                        List<Object> values = new ArrayList<>(row.size());
                        for (int i = 0; i < row.size(); i++) {
                            values.add(row.get(i));
                        }
                        values.set(referrer.def().columnIndex(r.column()), null);
                        writeRow(referrer, rid, rk, rk, row, Row.of(values), at);
                    }
                }
            }
        }
    }

    /** The IDs of the rows of {@code referrer} whose reference {@code r} names {@code id}, in this transaction's view. */
    private List<Id> referrers(Catalog.Table referrer, RefDef r, Id id, Timestamp at) {
        SecondaryIndex idx = reverseIndex(referrer, r);
        SecondaryIndex.Bounds b = idx.bounds(KeyRange.equal(id));
        List<Id> out = new ArrayList<>();
        for (byte[] entry : range(idx.objectId(), b.from(), b.to(), at).keySet()) {
            out.add(idx.id(entry));
        }
        return out;
    }

    private SecondaryIndex reverseIndex(Catalog.Table referrer, RefDef r) {
        String name = referrer.def().reverseIndex(r).name();
        for (SecondaryIndex idx : shard.indexes(referrer)) {
            if (idx.def().name().equals(name)) {
                return idx;
            }
        }
        throw new IllegalStateException("no reverse index " + name);
    }

    private void buffer(CommitRecord.Write w) {
        CommitRecord.Write old = set(writes, new CommitRequest.ObjectKey(w.objectId(), w.key()), w);
        bytes += size(w) - (old == null ? 0 : size(old));
        staged.add(w);
    }

    // ---- hierarchies ----

    @Override
    public void reparent(Ref<?> ref, Ref<?> newParent) {
        changing(() -> reparenting(ref, newParent));
    }

    private void reparenting(Ref<?> ref, Ref<?> newParent) {
        Timestamp at = statement();
        Catalog.Table t = seenOf(ref.id(), at);
        if (!t.def().hierarchical()) {
            throw new EngineException(t.def().name() + " has no parent");
        }
        RefDef p = t.def().parentRef();
        if (access(at) != null) {
            access(at).require(Action.UPDATE, t.def().name(), List.of(p.column()));
        }
        Catalog.Table parentTable = table(p.target(), at);
        if (newParent.id().classifier() != parentTable.id()) {
            throw new EngineException(newParent.id() + " is not a " + p.target() + ", the parent of " + t.def().name());
        }
        byte[] oldKey = rowKey(t, ref.id(), at);
        Row before = oldKey == null ? null : rowAt(t, oldKey, at);
        if (before == null || !passes(t, ref.id(), before, Action.UPDATE, at)) {
            throw new EngineException(t.def().name() + " " + ref.id() + " does not exist");
        }
        byte[] parentKey = rowKey(parentTable, newParent.id(), at);
        if (parentKey == null || rowAt(parentTable, parentKey, at) == null) {
            throw new EngineException(p.target() + " " + newParent.id() + " does not exist");
        }
        List<Object> values = new ArrayList<>(before.size());
        for (int i = 0; i < before.size(); i++) {
            values.add(before.get(i));
        }
        values.set(t.def().columnIndex(p.column()), newParent.id());
        if (access(at) != null) {
            checked(access(at), t, Action.UPDATE, Row.of(values));
        }
        move(t, ref.id(), oldKey, concat(parentKey, idKey(ref.id())), before, Row.of(values), at);
    }

    /** Moves row {@code id} of {@code t}, its extensions and its subtree from {@code oldKey} to {@code newKey}. */
    private void move(Catalog.Table t, Id id, byte[] oldKey, byte[] newKey, Row before, Row after, Timestamp at) {
        // Children first: they are found through the reverse index of their parent reference, by ID, and their
        // keys through their own ID index, so the order matters only for reading the old keys.
        for (Map.Entry<Catalog.Table, RefDef> e : schema(at).referencesTo(t.def().name())) {
            Catalog.Table child = e.getKey();
            if (!e.getValue().column().equals(child.def().parent())) {
                continue;
            }
            for (Id cid : referrers(child, e.getValue(), id, at)) {
                byte[] childKey = rowKey(child, cid, at);
                Row row = rowAt(child, childKey, at);
                move(child, cid, childKey, concat(newKey, idKey(cid)), row, row, at);
            }
        }
        for (Catalog.Table x : schema(at).extensionsOf(t.def().name())) {
            Row row = rowAt(x, oldKey, at);
            if (row != null) {
                writeRow(x, id, oldKey, newKey, row, row, at);
            }
        }
        writeRow(t, id, oldKey, newKey, before, after, at);
    }

    @Override
    public <T> List<T> under(Ref<?> ancestor, EntityType<T> type) {
        Timestamp at = statement();
        shard.registry.require(type.javaType(), type);
        Catalog.Table t = seen(type.table().name(), at);
        reads(t, at);
        ancestry(t, ancestor.id(), at);
        Registry.Mapping mapping = shard.registry.mapping(t, type);
        List<T> out = new ArrayList<>();
        for (Map.Entry<Id, Row> e : seenRows(t, subtree(t, ancestor.id(), at), at)) {
            out.add(type.fromRow(e.getKey(), mapping.fromStored(e.getValue())));
        }
        return out;
    }

    @Override
    public RowCursor scanUnder(String table, Id ancestor) {
        Timestamp at = statement();
        Catalog.Table t = seen(table, at);
        reads(t, at);
        ancestry(t, ancestor, at);
        return cursor(seenRows(t, subtree(t, ancestor, at), at).iterator());
    }

    /** The rows of {@code t} whose storage keys begin with the entity {@code ancestor}'s, in key order. */
    private List<Map.Entry<Id, Row>> subtree(Catalog.Table t, Id ancestor, Timestamp at) {
        Catalog.Table a = tableOf(ancestor, at);
        if (a.id() == t.id() || !schema(at).descends(t.def().name(), a.def().name())) {
            throw new EngineException(t.def().name() + " is not below " + a.def().name() + " in a hierarchy");
        }
        byte[] prefix = rowKey(a, ancestor, at);
        List<Map.Entry<Id, Row>> out = new ArrayList<>();
        if (prefix == null) {
            return out;
        }
        for (Map.Entry<byte[], byte[]> e : range(t.id(), prefix, Keys.prefixEnd(prefix), at).entrySet()) {
            out.add(Map.entry((Id) Keys.decode(e.getKey()).getLast(), decode(t, e.getValue())));
        }
        return out;
    }

    // ---- extensions ----

    @Override
    public <B, X extends Extension<B>> void promote(Ref<B> base, X extension) {
        changing(() -> promoting(base, extension));
    }

    private <B, X extends Extension<B>> void promoting(Ref<B> base, X extension) {
        if (extension == null) {
            throw new EngineException("promote to null");
        }
        Timestamp at = statement();
        ExtensionType<?, ?> type = shard.registry.extensionTypeOf(extension);
        Catalog.Table x = seen(type.table().name(), at);
        Catalog.Table b = table(x.def().extensionOf(), at);
        if (base.id().classifier() != b.id()) {
            throw new EngineException(base.id() + " is not a " + b.def().name() + ", which " + x.def().name()
                    + " extends");
        }
        Row row;
        try {
            row = shard.registry.mapping(x, type.table(), type.javaType().getSimpleName())
                    .toStored(rowOf(type, extension));
        } catch (IllegalArgumentException e) {
            throw new EngineException(type.javaType().getSimpleName() + ": " + e.getMessage(), e);
        }
        check(x, row, at);
        writes(x, base.id(), row, at);
        upsert(x, base.id(), row, at);
    }

    @SuppressWarnings("unchecked")
    private static <X extends Extension<B>, B> Row rowOf(ExtensionType<X, B> type, Object extension) {
        return type.toRow((X) extension);
    }

    @Override
    public <B, X extends Extension<B>> Optional<X> extension(Ref<B> base, ExtensionType<X, B> type) {
        Timestamp at = statement();
        shard.registry.require(type.javaType(), type);
        Catalog.Table x = seen(type.table().name(), at);
        reads(x, at);
        byte[] key = rowKey(x, base.id(), at);
        Row row = key == null ? null : seenRow(x, base.id(), rowAt(x, key, at), at);
        return row == null ? Optional.empty() : Optional.of(type.fromRow(
                shard.registry.mapping(x, type.table(), type.javaType().getSimpleName()).fromStored(row)));
    }

    @Override
    public <B, X extends Extension<B>> void demote(Ref<B> base, ExtensionType<X, B> type) {
        changing(() -> demoting(base, type));
    }

    private <B, X extends Extension<B>> void demoting(Ref<B> base, ExtensionType<X, B> type) {
        Timestamp at = statement();
        shard.registry.require(type.javaType(), type);
        Catalog.Table x = seen(type.table().name(), at);
        requires(Action.DELETE, x, at);
        if (deletable(x, base.id(), at)) {
            deleteRow(x, base.id(), at);
        }
    }

    // ---- vectors (slice 4 plan §7.3) ----

    /** A space and the entity table and vector table of one of its types, at {@code at}. */
    private record SpaceOn(EmbeddingDef space, Catalog.Table entity, Catalog.Table vectors) {
    }

    private SpaceOn spaceOn(String table, String key, Timestamp at) {
        Catalog.Schema s = schema(at);
        EmbeddingDef space = s.embedding(key).filter(e -> access(at) == null || access(at).sees(e))
                .orElseThrow(() -> new EngineException("no embedding " + key));
        if (!space.tables().contains(table)) {
            throw new EngineException("embedding " + key + " does not apply to " + table + ", but to "
                    + space.tables());
        }
        return new SpaceOn(space, seen(table, at), table(space.storage(table), at));
    }

    @Override
    public void embed(String table, Id id, String key, Vec vec, String instruction) {
        changing(() -> embedding(table, id, key, vec, instruction, null));
    }

    /** A vector written on condition: its version, which of the version's tables, the entity's storage key, its token. */
    private record Conditional(String space, int table, byte[] key, long token) {
    }

    /**
     * Writes {@code v} for entity {@code id} if the entity's sources are, in this transaction's view, those its token
     * stands for (slice 6 plan P-10); if not, the commit ends as {@link Outcome.Stale}. The entity's row is guarded, as by
     * any vector, so an edit after the snapshot refuses the commit too ({@code vector_matches}).
     */
    void embed(String table, Id id, dev.vexelray.knowledge.api.Write.Vector v) {
        changing(() -> embedding(table, id, v.space(), v.vec(), v.instruction(), v.token()));
    }

    /** The version {@code key}, whose entities the role may read the sources of and embed: all of its tables. */
    EmbeddingDef toEmbed(String key) {
        Timestamp at = statement();
        Access a = access(at);
        EmbeddingDef space = schema(at).embedding(key).filter(e -> a == null || a.sees(e))
                .orElseThrow(() -> new EngineException("no embedding " + key));
        for (String table : space.tables()) {
            if (a != null) {
                a.require(Action.SELECT, table, space.sources());
            }
            embeds(seen(table, at), at);
        }
        return space;
    }

    /** Refuses a write of {@code t}'s entities' vectors without {@code EMBED} or {@code UPDATE} on it (P-12). */
    private void embeds(Catalog.Table t, Timestamp at) {
        Access a = access(at);
        if (a != null) {
            a.requireEmbed(t.def().name());
        }
    }

    /** Whether its role may write entity {@code id}'s vector: by {@code EMBED} where it sees the row, by {@code UPDATE} where it may update it. */
    private boolean embeddable(Catalog.Table t, Id id, Row row, Timestamp at) {
        Access a = access(at);
        return a == null || a.may(Action.EMBED, t.def().name()) && passes(t, id, row, Action.SELECT, at)
                || a.may(Action.UPDATE, t.def().name()) && passes(t, id, row, Action.UPDATE, at);
    }

    /**
     * What is to be embedded of entity {@code id} at this snapshot; {@code null} if it is gone, the role may not see or
     * embed it, or it has its current vector.
     */
    dev.vexelray.knowledge.api.vector.EmbedWork work(EmbeddingDef space, String table, Id id) {
        Timestamp at = statement();
        SpaceOn on = spaceOn(table, space.key(), at);
        TableDef def = on.entity().def();
        Row row = current(on.entity(), id, at);
        if (row == null || !passes(on.entity(), id, row, Action.SELECT, at)
                || !embeddable(on.entity(), id, row, at)) {
            return null;
        }
        Row vector = current(on.vectors(), id, at);
        if (vector != null && Vectors.current(space, def, row, vector)) {
            return null;
        }
        List<Object> sources = new ArrayList<>();
        space.sources().forEach(s -> sources.add(row.get(def.columnIndex(s))));
        return new dev.vexelray.knowledge.api.vector.EmbedWork(table, id, Row.of(sources),
                Vectors.digest(space, def, row, null));
    }

    /** The bytes {@code w}'s sources take, encoded. */
    int size(EmbeddingDef space, dev.vexelray.knowledge.api.vector.EmbedWork w) {
        TableDef def = seen(w.table(), statement()).def();
        return dev.vexelray.knowledge.encoding.RowCodec.encode(space.sources().stream()
                .map(s -> def.columns().get(def.columnIndex(s)).type()).toList(), w.sources()).length;
    }

    private void embedding(String table, Id id, String key, Vec vec, String instruction, Long token) {
        Timestamp at = statement();
        SpaceOn on = spaceOn(table, key, at);
        EmbeddingDef space = on.space();
        embeds(on.entity(), at);
        if (space.state() == EmbeddingState.RETIRED) {
            throw new EngineException("embedding " + key + " is retired");
        }
        if (vec == null || vec.type() != space.type() || vec.dims() != space.dims()) {
            throw new EngineException("embedding " + key + " holds " + space.type() + "[" + space.dims()
                    + "] vectors, not " + (vec == null ? "null" : vec.type() + "[" + vec.dims() + "]"));
        }
        if (id.classifier() != on.entity().id()) {
            throw new EngineException(id + " is not a " + table);
        }
        Row row = current(on.entity(), id, at);
        boolean there = row != null && embeddable(on.entity(), id, row, at);
        if (token != null) {
            if (row != null) {
                conditional.add(new Conditional(key, space.tables().indexOf(table), rowKey(on.entity(), id, at), token));
            }
            if (!there || token != Vectors.digest(space, on.entity().def(), row, null)) {
                stale.add(table + " " + id);
                return;
            }
        }
        if (!there) {
            throw new EngineException(table + " " + id + " does not exist; write it before its vector");
        }
        Row vector = Vectors.row(space, on.entity().def(), row, vec, instruction);
        check(on.vectors(), vector, at);
        upsert(on.vectors(), id, vector, at);
    }

    @Override
    public void unembed(String table, Id id, String key) {
        changing(() -> unembedding(table, id, key));
    }

    private void unembedding(String table, Id id, String key) {
        Timestamp at = statement();
        SpaceOn on = spaceOn(table, key, at);
        embeds(on.entity(), at);
        Row of = current(on.entity(), id, at);
        if (of == null || embeddable(on.entity(), id, of, at)) {
            deleteRow(on.vectors(), id, at);
        }
    }

    @Override
    public Optional<Embedded> vector(String table, Id id, String key) {
        Timestamp at = statement();
        SpaceOn on = spaceOn(table, key, at);
        reads(on.entity(), at);
        Row row = seenRow(on.entity(), id, current(on.entity(), id, at), at);
        Row vector = row == null ? null : current(on.vectors(), id, at);
        return vector == null ? Optional.empty()
                : Optional.of(Vectors.read(on.space(), on.entity().def(), row, vector));
    }

    @Override
    public Optional<EmbeddingDef> embedding(String name) {
        Timestamp at = statement();
        Access a = access(at);
        return Shard.space(a == null ? schema(at) : a.visible(), name);
    }

    // ---- entities ----

    @Override
    public <T> Ref<T> newRef(EntityType<T> type) {
        Timestamp at = statement();
        shard.registry.require(type.javaType(), type);
        return Ref.of(leader.generator.next(seen(type.table().name(), at).id()));
    }

    @Override
    public <T> void put(T entity) {
        changing(() -> putting(entity));
    }

    private <T> void putting(T entity) {
        if (entity == null) {
            throw new EngineException("put(null)");
        }
        Timestamp at = statement();
        EntityType<T> type = shard.registry.typeOf(entity);
        Catalog.Table t = seen(type.table().name(), at);
        Ref<T> ref = type.id(entity);
        if (ref == null) {
            throw new EngineException(type.javaType().getSimpleName() + " has a null @Id");
        }
        Id id = ref.id();
        if (id.classifier() != t.id()) {
            throw new EngineException(id + " has classifier " + id.classifier() + ", not " + t.def().name() + "'s "
                    + t.id());
        }
        Row row;
        try {
            row = shard.registry.mapping(t, type).toStored(type.toRow(entity));
        } catch (IllegalArgumentException e) {
            throw new EngineException(type.javaType().getSimpleName() + ": " + e.getMessage(), e);
        }
        check(t, row, at);
        writes(t, id, row, at);
        upsert(t, id, row, at);
    }

    @Override
    public <T> Optional<T> get(Ref<T> ref) {
        Timestamp at = statement();
        Catalog.Table t = seenOf(ref.id(), at);
        reads(t, at);
        EntityType<T> type = shard.registry.typeOf(t);
        Row row = seenRow(t, ref.id(), current(t, ref.id(), at), at);
        return row == null ? Optional.empty()
                : Optional.of(type.fromRow(ref.id(), shard.registry.mapping(t, type).fromStored(row)));
    }

    @Override
    public void delete(Ref<?> ref) {
        changing(() -> deleting(ref));
    }

    private void deleting(Ref<?> ref) {
        Timestamp at = statement();
        Catalog.Table t = seenOf(ref.id(), at);
        requires(Action.DELETE, t, at);
        if (deletable(t, ref.id(), at)) {
            deleteRow(t, ref.id(), at);
        }
    }

    // ---- reads ----

    /** Row {@code id} of {@code t} as this transaction sees it at {@code at}; {@code null} if none. */
    private Row current(Catalog.Table t, Id id, Timestamp at) {
        byte[] key = rowKey(t, id, at);
        return key == null ? null : rowAt(t, key, at);
    }

    @Override
    public Optional<Row> get(String table, Id id) {
        Timestamp at = statement();
        Catalog.Table t = seen(table, at);
        reads(t, at);
        return Optional.ofNullable(seenRow(t, id, current(t, id, at), at));
    }

    @Override
    public RowCursor scan(String table) {
        Timestamp at = statement();
        Catalog.Table t = seen(table, at);
        reads(t, at);
        return cursor(seenRows(t, scanRows(t, at), at).iterator());
    }

    private List<Map.Entry<Id, Row>> scanRows(Catalog.Table t, Timestamp at) {
        TreeMap<byte[], byte[]> found = range(t.id(), new byte[0], null, at);
        List<Map.Entry<Id, Row>> out = new ArrayList<>();
        for (Map.Entry<byte[], byte[]> e : found.entrySet()) {
            out.add(Map.entry((Id) Keys.decode(e.getKey()).getLast(), decode(t, e.getValue())));
        }
        return out;
    }

    @Override
    public RowCursor scanIndex(String index, KeyRange range) {
        Timestamp at = statement();
        Map.Entry<Catalog.Table, Integer> where = schema(at).index(index)
                .filter(w -> access(at) == null || access(at).sees(w.getKey().def().name()))
                .orElseThrow(() -> new EngineException("no index " + index));
        reads(where.getKey(), at);
        return cursor(seenRows(where.getKey(), indexRows(where.getKey(), index, range, at), at).iterator());
    }

    private List<Map.Entry<Id, Row>> indexRows(Catalog.Table t, String index, KeyRange range, Timestamp at) {
        if (t.isBuilding(index)) {
            throw new EngineException("index " + index + " is being built, and is not read until it is public");
        }
        SecondaryIndex idx = shard.indexes(t).stream().filter(i -> i.def().name().equals(index)).findFirst()
                .orElseThrow(() -> new EngineException(t.def().name() + " has no index " + index));
        SecondaryIndex.Bounds bounds;
        try {
            bounds = idx.bounds(range);
        } catch (IllegalArgumentException e) {
            throw new EngineException(e.getMessage(), e);
        }
        List<Map.Entry<Id, Row>> out = new ArrayList<>();
        for (byte[] entry : range(idx.objectId(), bounds.from(), bounds.to(), at).keySet()) {
            Id id = idx.id(entry);
            Row row = current(t, id, at);
            if (row == null) {
                throw new EngineException("index " + index + " names " + id + ", which " + t.def().name()
                        + " does not hold at " + at);
            }
            out.add(Map.entry(id, row));
        }
        return out;
    }

    /** One statement's reads, for the query executor: all at one snapshot. */
    QueryReads reads() {
        Timestamp at = statement();
        return new QueryReads() {
            @Override
            public Timestamp at() {
                return at;
            }

            @Override
            public Catalog.Schema schema() {
                return Transaction.this.schema(at);
            }

            @Override
            public List<SecondaryIndex> indexes(Catalog.Table t) {
                return shard.indexes(t);
            }

            @Override
            public List<Map.Entry<Id, Row>> scan(Catalog.Table t) {
                return seenRows(t, scanRows(t, at), at);
            }

            @Override
            public List<Map.Entry<Id, Row>> scanIndex(Catalog.Table t, String index, KeyRange range) {
                return seenRows(t, indexRows(t, index, range, at), at);
            }

            @Override
            public Row get(Catalog.Table t, Id id) {
                return seenRow(t, id, current(t, id, at), at);
            }

            @Override
            public List<Map.Entry<Id, Row>> under(Catalog.Table t, Id ancestor) {
                return seenRows(t, subtree(t, ancestor, at), at);
            }

            @Override
            public Object entity(Catalog.Table t, Id id, Row stored) {
                EntityType<Object> type = shard.registry.typeOf(t);
                return type.fromRow(id, shard.registry.mapping(t, type).fromStored(stored));
            }

            @Override
            public VectorIndexes.Hits vectorSearch(Catalog.Table vectors, dev.vexelray.knowledge.api.vector.ScoreMode metric,
                                                   Vec query, int beam, java.util.function.Predicate<Id> accept) {
                java.util.Set<Id> own = new java.util.HashSet<>();
                for (Written w : rows.values()) {
                    if (w.table().id() == vectors.id()) {
                        own.add(w.id());
                    }
                }
                // Row security is a filter like any other: the index takes only entities the role may see, so a
                // filtered search still finds k where k are visible (A-7).
                Access a = Transaction.this.access(at);
                java.util.function.Predicate<Id> seen = accept;
                if (a != null && a.using(a.authority(vectors.def().name()), Action.SELECT) != null) {
                    Catalog.Table entity = table(a.authority(vectors.def().name()), at);
                    seen = accept.and(id -> {
                        Row of = current(entity, id, at);
                        return of != null && passes(entity, id, of, Action.SELECT, at);
                    });
                }
                // The index takes each commit as it is applied, so a search waits for those in flight that write vectors.
                shard.serve(new CommitRequest.RangeRead(vectors.id(), new byte[0], null), at);
                VectorIndexes.Hits hits = shard.vectors.search(vectors, metric, query, beam, at, seen, own);
                alive();
                return hits;
            }

            @Override
            public Timestamp covered(EmbeddingDef space) {
                return shard.coverages.at(space, at);
            }

            @Override
            public Access access() {
                return Transaction.this.access(at);
            }

            @Override
            public dev.vexelray.knowledge.vector.VectorIndexPlugins vectorPlugins() {
                return shard.settings.vectorIndexes();
            }
        };
    }

    /** The live keys of {@code objectId} in {@code [from, to)} at {@code at} with their values, own writes applied. */
    private TreeMap<byte[], byte[]> range(int objectId, byte[] from, byte[] to, Timestamp at) {
        CommitRequest.RangeRead read = new CommitRequest.RangeRead(objectId, from, to);
        shard.serve(read, at);
        reads.add(read);
        TreeMap<byte[], byte[]> found = new TreeMap<>(Arrays::compareUnsigned);
        try (VersionStore.Cursor c = shard.store.scan(objectId, from, to, at)) {
            while (c.next()) {
                found.put(c.key(), c.value());
            }
        } catch (IOException e) {
            throw new EngineException("scanning object " + objectId, e);
        }
        alive();
        for (CommitRecord.Write w : writes.values()) {
            if (read.covers(w.objectId(), w.key())) {
                if (w.isTombstone()) {
                    found.remove(w.key());
                } else {
                    found.put(w.key(), w.value());
                }
            }
        }
        return found;
    }

    private static RowCursor cursor(Iterator<Map.Entry<Id, Row>> it) {
        return new RowCursor() {
            Map.Entry<Id, Row> current;

            @Override
            public boolean next() {
                current = it.hasNext() ? it.next() : null;
                return current != null;
            }

            @Override
            public Id id() {
                return entry().getKey();
            }

            @Override
            public Row row() {
                return entry().getValue();
            }

            private Map.Entry<Id, Row> entry() {
                if (current == null) {
                    throw new NoSuchElementException();
                }
                return current;
            }

            @Override
            public void close() {
            }
        };
    }

    // ---- commit ----

    @Override
    public Outcome commit(CommitOptions options) {
        return shard.await(commitAsync(options));
    }

    @Override
    public CompletableFuture<Outcome> commitAsync(CommitOptions commit) {
        open();
        byte[] idempotencyKey = Shard.widen(role, commit.idempotencyKey());
        if (idempotencyKey != null && !writes.isEmpty() && bytes + 2L * idempotencyKey.length
                > shard.settings.store().log().maxRecordBytes() - RECORD_OVERHEAD) {
            throw new EngineException("the transaction, with its idempotency key, is more than a commit holds");
        }
        if (priority != null) {
            leader.priorities.committing(priority);
        }
        finished = true;
        if (!stale.isEmpty()) {
            done("a vector it writes is stale", false);
            released();
            // Sent again under a key already decided, it is owed how that ended, though its sources have changed since.
            Outcome before = idempotencyKey == null ? null : leader.sequencer.decided(idempotencyKey);
            if (before != null) {
                shard.awaitApplied(shard.hlc.now());
            }
            return CompletableFuture.completedFuture(before != null ? new Outcome.Duplicate(before)
                    : new Outcome.Stale(stale));
        }
        if (writes.isEmpty()) {
            done("committed nothing", false);
            return CompletableFuture.completedFuture(new Outcome.Committed(statement));
        }
        Timestamp stamp = shard.hlc.current();
        if (commit.stamp() != null) {
            if (!options.trusted()) {
                done("its commit was refused", false);
                throw new EngineException("only a trusted client proposes a commit timestamp");
            }
            if (!shard.hlc.withinOffset(commit.stamp())) {
                done("its commit was refused", false);
                throw new EngineException("a commit stamp of " + commit.stamp() + " is more than max_offset ahead");
            }
            stamp = commit.stamp();
        }
        Map<CommitRequest.ObjectKey, CommitRequest.ReadItem> guardItems = new LinkedHashMap<>();
        for (Map.Entry<Integer, byte[]> g : guards.entrySet()) {
            guardItems.put(new CommitRequest.ObjectKey(SystemObjects.TABLE, g.getValue()),
                    new CommitRequest.KeyRead(SystemObjects.TABLE, g.getValue()));
        }
        String violated;
        try {
            violated = constraints(guardItems);
        } catch (RuntimeException e) {
            done("its commit failed: " + e.getMessage(), false);
            throw e;
        }
        if (violated != null) {
            done("constraint violated: " + violated, false);
            return CompletableFuture.completedFuture(new Outcome.ConstraintViolated(violated));
        }
        Timestamp snapshot = options.isolation() == Isolation.READ_COMMITTED ? firstWrite : begun;
        List<UniqueCheck> unique = new ArrayList<>();
        for (Written w : rows.values()) {
            if (w.row() != null) {
                for (SecondaryIndex index : shard.indexes(w.table())) {
                    index.uniqueCheck(w.id(), w.row()).ifPresent(unique::add);
                }
            }
        }
        CommitRequest request = new CommitRequest(shard.nextTxnId(), idempotencyKey,
                snapshot, stamp,
                options.trusted(), options.priority(), List.copyOf(writes.values()), List.copyOf(guardItems.values()),
                reads, unique, priority == null ? 0 : priority.id);
        return leader.sequencer.submit(request).whenComplete((o, e) -> {
            done(o == null ? "its commit failed: " + e : ended(o), o instanceof Outcome.Committed);
            if (o == null || !o.committed()) {
                released();
            }
        });
    }

    /** The vectors it was to write on condition are not written: their entities may be handed out again. */
    private void released() {
        for (Conditional c : conditional) {
            shard.coverages.release(c.space(), c.table(), c.key(), c.token());
        }
    }

    /** How a commit ended, for the audit: no rows or values. */
    private static String ended(Outcome o) {
        return switch (o) {
            case Outcome.Committed(Timestamp at) -> "committed at " + at;
            case Outcome.Conflict c -> "its commit conflicted";
            case Outcome.Claimed c -> "its commit met a claim";
            case Outcome.DeadlineExceeded d -> "its commit was past its deadline";
            case Outcome.Stale s -> "a vector it writes was stale";
            case Outcome.ConstraintViolated v -> "its commit violated a constraint";
            case Outcome.Duplicate(Outcome first) -> "a duplicate: " + ended(first);
        };
    }

    /** It reads no more: its snapshot holds back nothing, and a priority transaction's claims go. */
    private void done(String how, boolean committed) {
        if (priority == null) {
            shard.closed(begun);
        } else {
            leader.priorities.finished(priority, how, committed);
        }
    }

    /**
     * Checks the final writes against the checks and references of their tables, adding the guards references need
     * (slice 2 plan §7.4, §7.5). An extension row's base is checked and guarded like a reference's target.
     *
     * @return the first constraint violated, described; {@code null} if none
     */
    private String constraints(Map<CommitRequest.ObjectKey, CommitRequest.ReadItem> guardItems) {
        Timestamp at = statement;
        Catalog.Schema s = schema(at);
        String violated = null;
        for (Written w : List.copyOf(rows.values())) {
            Catalog.Table t = w.table();
            String name = t.def().name();
            if (w.row() != null) {
                for (Shard.NamedCheck k : shard.checks(t)) {
                    if (violated == null && k.check().violated((source, column) ->
                            w.row().get(t.def().columnIndex(column)))) {
                        violated = "check " + name + "." + k.name() + " fails for " + w.id();
                    }
                }
                List<Target> targets = new ArrayList<>();
                for (RefDef r : t.def().references()) {
                    if (w.row().get(t.def().columnIndex(r.column())) instanceof Id v) {
                        targets.add(new Target(r.target(), v, "reference " + name + "." + r.column() + " of " + w.id()
                                + " names"));
                    }
                }
                if (t.def().extensionOf() != null) {
                    targets.add(new Target(t.def().extensionOf(), w.id(), "extension " + name + " of"));
                }
                for (Target target0 : targets) {
                    String targetName = target0.table();
                    Id v = target0.id();
                    String what = target0.what();
                    Catalog.Table target = s.table(targetName).orElse(null);
                    if (target == null) {
                        violated = violated != null ? violated : what + " " + targetName + ", which does not exist";
                        continue;
                    }
                    byte[] key = rowKey(target, v, at);
                    if (violated == null && (key == null || rowAt(target, key, at) == null)) {
                        violated = what + " " + targetName + " " + v + ", which does not exist";
                    }
                    if (key != null) {
                        guardItems.putIfAbsent(new CommitRequest.ObjectKey(target.id(), key),
                                new CommitRequest.KeyRead(target.id(), key));
                    }
                }
            } else {
                for (Map.Entry<Catalog.Table, RefDef> e : s.referencesTo(name)) {
                    Catalog.Table referrer = e.getKey();
                    RefDef r = e.getValue();
                    SecondaryIndex idx = reverseIndex(referrer, r);
                    SecondaryIndex.Bounds b = idx.bounds(KeyRange.equal(w.id()));
                    TreeMap<byte[], byte[]> left = range(idx.objectId(), b.from(), b.to(), at);
                    if (violated == null && !left.isEmpty()) {
                        violated = "delete of " + name + " " + w.id() + " is restricted: "
                                + referrer.def().name() + "." + r.column() + " of " + idx.id(left.firstKey())
                                + " refers to it";
                    }
                    guardItems.putIfAbsent(new CommitRequest.ObjectKey(idx.objectId(), b.from()),
                            new CommitRequest.RangeRead(idx.objectId(), b.from(), b.to()));
                }
            }
        }
        return violated != null ? violated : synchronousVectors(s, at);
    }

    /**
     * Synchronous spaces' promises (slice 4 plan §7.3): every entity this transaction inserts, or whose sources it
     * changes, gets a vector in each enforced space over its type, computed from the sources it commits with; and no
     * vector of an enforced space is removed from an entity that stays. A space that becomes enforced after the
     * snapshot rewrites its tables' catalog rows, which this transaction guards, so it cannot slip past.
     *
     * @return the first promise broken, described; {@code null} if none
     */
    private String synchronousVectors(Catalog.Schema s, Timestamp at) {
        for (Written w : List.copyOf(rows.values())) {
            Catalog.Table t = w.table();
            String name = t.def().name();
            if (t.def().isSystem()) {
                String key = EmbeddingDef.keyOfStorage(name);
                EmbeddingDef space = key == null ? null : s.embedding(key).orElse(null);
                if (w.row() == null && space != null && space.enforced()
                        && current(table(t.def().extensionOf(), at), w.id(), at) != null) {
                    return "embedding " + key + " is synchronous: the vector of " + t.def().extensionOf() + " "
                            + w.id() + " cannot be removed while it exists";
                }
                continue;
            }
            if (w.row() == null) {
                continue;
            }
            Row origin = origins.get(new CommitRequest.ObjectKey(t.id(), idKey(w.id())));
            for (String key : s.embeddingsOn(name)) {
                EmbeddingDef space = s.embedding(key).orElseThrow();
                if (!space.enforced() || origin != null && Vectors.sameSources(space, t.def(), origin, w.row())) {
                    continue;
                }
                Catalog.Table vt = table(space.storage(name), at);
                Written v = rows.get(new CommitRequest.ObjectKey(vt.id(), idKey(w.id())));
                if (v == null || v.row() == null) {
                    return "embedding " + key + " is synchronous: " + name + " " + w.id()
                            + (origin == null ? " is inserted" : " changes a source") + " without its vector";
                }
                if (!Vectors.current(space, t.def(), w.row(), v.row())) {
                    return "embedding " + key + " is synchronous: the vector of " + name + " " + w.id()
                            + " was computed from other sources than it commits with; embed it after the change";
                }
            }
        }
        return null;
    }

    /** A row a written row needs to exist: a reference's target or an extension's base, described. */
    private record Target(String table, Id id, String what) {
    }

    @Override
    public void close() {
        if (!finished) {
            finished = true;
            done("abandoned", false);
        }
    }

    private void open() {
        if (finished) {
            throw new EngineException("the transaction has committed or closed");
        }
        alive();
    }

    static byte[] idKey(Id id) {
        try {
            return Keys.encode(ID, List.of(id));
        } catch (IllegalArgumentException e) {
            throw new EngineException(e.getMessage(), e);
        }
    }

    private static byte[] concat(byte[] a, byte[] b) {
        ByteWriter out = new ByteWriter();
        out.writeBytes(a);
        out.writeBytes(b);
        return out.toByteArray();
    }

    private static Row decode(Catalog.Table t, byte[] value) {
        try {
            return RowCodec.decode(t.def().types(), value);
        } catch (MalformedException e) {
            throw new EngineException("a row of " + t.def().name() + " is damaged: " + e.getMessage(), e);
        }
    }
}
