package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.NotLeader;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.PriorityInfo;
import dev.vexelray.knowledge.api.security.SecurityEvent;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The open priority transactions (slice 6 plan §6.2): how each begins, stays within its limits and ends.
 *
 * <p><b>It begins</b> by claiming what it was asked to, all or none, and only then takes its snapshot, so nothing it
 * claimed can have changed after the snapshot ({@code claim_then_snapshot}). What a claim covers is worked out from the
 * catalog and the hierarchy, which could change before the grant, so it is worked out again at the snapshot; if it
 * came out differently, the claims are dropped and it begins again.
 *
 * <p><b>It ends</b> once, whoever ends it first: its commit, its own close, an admin, its age or its budget. Whichever it
 * is, its snapshot stops holding back the horizon and its claims are released. Taking a claim, starting to commit and
 * ending exclude each other, so no claim is queued after its release and no transaction commits once ended.
 *
 * <p>{@link #step} ends those past their age. The compactor's step calls it, which runs periodically; a transaction's
 * own calls, and the next to begin, look too.
 */
final class Priorities {

    private static final int ATTEMPTS = 5;

    private enum State { OPEN, COMMITTING, ENDED }

    /** One of them. Its lock guards its state and snapshot; only its own transaction writes the two counts. */
    static final class Open {
        final long id;
        final String role;
        final Timestamp begun;
        private State state = State.OPEN;
        private String why;
        private Timestamp snapshot;
        volatile long rows;
        volatile long bytes;

        Open(long id, String role, Timestamp begun) {
            this.id = id;
            this.role = role;
            this.begun = begun;
        }
    }

    private final Shard shard;
    private final Leader leader;
    private final PrioritySettings settings;
    private final ConcurrentSkipListMap<Long, Open> open = new ConcurrentSkipListMap<>();

    Priorities(Shard shard, Leader leader, PrioritySettings settings) {
        this.shard = shard;
        this.leader = leader;
        this.settings = settings;
    }

    /** Ends every one that is open, as their leader stops. One that is committing ends with its commit's answer. */
    void stop(String why) {
        open.values().forEach(p -> end(p, why));
    }

    PrioritySettings settings() {
        return settings;
    }

    // ---- beginning ----

    /**
     * Begins a priority transaction as {@code role}, which holds the privilege.
     *
     * @throws WriteRefused    if another priority transaction has claimed part of what it asks for
     * @throws EngineException if too many are open, it asks for more than its budget, or for what its role may not write
     */
    Transaction begin(TxnOptions options, String role) {
        long named = 0;
        for (Claim c : options.claims()) {
            named += c instanceof Claim.Rows r ? r.ids().size() : 0;
        }
        if (named > settings.rows()) {
            throw new EngineException(over(named));
        }
        step();
        Open p;
        synchronized (this) {
            if (open.size() >= settings.max()) {
                throw new EngineException(open.size() + " priority transactions are open, the most"
                        + " knowledge.priority.max allows; try again when one has ended");
            }
            p = new Open(shard.nextTxnId(), role, shard.hlc.now());
            open.put(p.id, p);
        }
        try {
            Timestamp snapshot = claimed(p, options.claims());
            Transaction t = new Transaction(shard, leader, options, snapshot, role, p);
            long rows = count(options.claims(), role, snapshot);
            if (rows > settings.rows()) {
                throw new EngineException(over(rows));
            }
            p.rows = rows;
            alive(p);
            shard.audit.record(role, null, SecurityEvent.PRIORITY_BEGUN, p.id + ": claimed "
                    + Claim.describe(options.claims()));
            return t;
        } catch (RuntimeException e) {
            end(p, null);
            throw e;
        }
    }

    private String over(long rows) {
        return "a priority transaction may claim " + settings.rows() + " rows (knowledge.priority.rows), and this one"
                + " claims " + (rows > settings.rows() + 1 ? rows : "more");
    }

    /** Claims {@code claims} for {@code p}, and answers a snapshot since which nothing they cover has changed. */
    private Timestamp claimed(Open p, List<Claim> claims) {
        Timestamp at = shard.hlc.now();
        if (claims.isEmpty()) {
            return at;
        }
        List<ClaimRequest.Want> wants = wants(claims, p.role, at);
        for (int i = 0; i < ATTEMPTS; i++) {
            if (claim(p, null, wants) instanceof ClaimRequest.Grant.Refused(Outcome why)) {
                throw new WriteRefused(why);
            }
            at = shard.hlc.now();
            List<ClaimRequest.Want> now = wants(claims, p.role, at);
            if (identity(now).equals(identity(wants))) {
                return at;
            }
            wants = now;
            release(p);
        }
        throw new EngineException("what this transaction claims kept changing: its tables' definitions, or where its"
                + " rows are in their hierarchy; try again");
    }

    /** Drops {@code p}'s claims, to make others. */
    private void release(Open p) {
        synchronized (p) {
            check(p);
            leader.sequencer.release(p.id);
        }
    }

    private static Set<List<Object>> identity(List<ClaimRequest.Want> wants) {
        Set<List<Object>> out = new LinkedHashSet<>();
        for (ClaimRequest.Want w : wants) {
            out.add(switch (w.item()) {
                case CommitRequest.KeyRead(int o, byte[] k) -> List.of(w.kind(), o, ByteBuffer.wrap(k));
                case CommitRequest.RangeRead(int o, byte[] from, byte[] to) -> List.of(w.kind(), o,
                        ByteBuffer.wrap(from), to == null ? "end" : ByteBuffer.wrap(to));
            });
        }
        return out;
    }

    /**
     * The keys and ranges {@code claims} cover at {@code at}: to write, each row's storage key, its entry in the ID index
     * of a hierarchical table, or the whole of a table and its indexes; to hold, each table's definition.
     */
    private List<ClaimRequest.Want> wants(List<Claim> claims, String role, Timestamp at) {
        shard.awaitApplied(at);
        Catalog.Schema schema = shard.schema(at);
        Access access = role.equals(dev.vexelray.knowledge.api.security.Role.OWNER) ? null : shard.access(role, at);
        List<ClaimRequest.Want> out = new ArrayList<>();
        Set<Catalog.Table> tables = new LinkedHashSet<>();
        for (Claim c : claims) {
            Catalog.Table t = writable(schema, access, c.table());
            tables.add(t);
            switch (c) {
                case Claim.Rows(String name, List<Id> ids) -> {
                    Catalog.Table base = t.def().extensionOf() == null ? t : Shard.table(schema, t.def().extensionOf());
                    for (Id id : ids) {
                        of(base, id);
                        byte[] key = Transaction.idKey(id);
                        if (base.def().hierarchical()) {
                            if (t == base) {
                                out.add(write(new CommitRequest.KeyRead(t.idIndexId(), key)));
                            }
                            key = value(base.idIndexId(), key, at);
                        }
                        if (key != null) {
                            out.add(write(new CommitRequest.KeyRead(t.id(), key)));
                        }
                    }
                }
                case Claim.Table all -> {
                    out.add(whole(t.id()));
                    t.indexIds().forEach(i -> out.add(whole(i)));
                    if (t.idIndexId() != 0) {
                        out.add(whole(t.idIndexId()));
                    }
                }
                case Claim.Subtree(String name, Id root) -> {
                    if (t.def().hierarchical()) {
                        out.add(write(new CommitRequest.KeyRead(t.idIndexId(), Transaction.idKey(root))));
                    }
                    byte[] key = storageKey(t, root, at);
                    for (Catalog.Table s : below(schema, t)) {
                        if (s.def().extensionOf() == null) {
                            writable(schema, access, s.def().name());
                        }
                        tables.add(s);
                        out.add(write(new CommitRequest.RangeRead(s.id(), key, Keys.prefixEnd(key))));
                    }
                }
            }
        }
        for (Catalog.Table t : tables) {
            out.add(new ClaimRequest.Want(new CommitRequest.KeyRead(SystemObjects.TABLE, t.catalogKey()),
                    ClaimRequest.Kind.HOLD));
        }
        return out;
    }

    private static ClaimRequest.Want write(CommitRequest.ReadItem item) {
        return new ClaimRequest.Want(item, ClaimRequest.Kind.WRITE);
    }

    private static ClaimRequest.Want whole(int objectId) {
        return write(new CommitRequest.RangeRead(objectId, new byte[0], null));
    }

    /** A table a client writes, that its role sees and may write in some way: a claim stops everyone else's writes. */
    private static Catalog.Table writable(Catalog.Schema schema, Access access, String name) {
        Catalog.Table t = Shard.table(schema, name);
        if (access != null) {
            if (!access.sees(name)) {
                throw new EngineException("no table " + name);
            }
            if (!access.may(Action.INSERT, name) && !access.may(Action.DELETE, name)
                    && t.def().columns().stream().noneMatch(c -> access.may(Action.UPDATE, name, c.name()))) {
                throw access.denied("claim " + name + ", which it may not write");
            }
        }
        if (t.def().isSystem()) {
            throw new EngineException("table " + name + " is the engine's, and is not claimed");
        }
        return t;
    }

    private static void of(Catalog.Table t, Id id) {
        if (id.classifier() != t.id()) {
            throw new EngineException(id + " is not a " + t.def().name());
        }
    }

    /** {@code t}, every table below it in its hierarchy, and the extensions of each: all keyed under its rows. */
    private static List<Catalog.Table> below(Catalog.Schema schema, Catalog.Table t) {
        List<Catalog.Table> out = new ArrayList<>();
        for (Catalog.Table s : schema.byId().values()) {
            if (s.def().extensionOf() == null && schema.descends(s.def().name(), t.def().name())) {
                out.add(s);
                out.addAll(schema.extensionsOf(s.def().name()));
            }
        }
        return out;
    }

    private byte[] storageKey(Catalog.Table t, Id id, Timestamp at) {
        of(t, id);
        byte[] key = Transaction.idKey(id);
        if (!t.def().hierarchical()) {
            return key;
        }
        byte[] found = value(t.idIndexId(), key, at);
        if (found == null) {
            throw new EngineException(t.def().name() + " " + id + " does not exist");
        }
        return found;
    }

    /** What is stored at {@code at}, which the caller has waited for the applied watermark to reach. */
    private byte[] value(int objectId, byte[] key, Timestamp at) {
        try {
            return shard.store.get(objectId, key, at);
        } catch (IOException e) {
            throw new EngineException("reading what a claim covers", e);
        }
    }

    /**
     * How many rows {@code claims} cover at {@code at}: those named, and those in each table or subtree. Stops just past
     * the budget. On the caller's thread, so a large claim does not hold up the sequencer.
     */
    private long count(List<Claim> claims, String role, Timestamp at) {
        shard.awaitApplied(at);
        Catalog.Schema schema = shard.schema(at);
        Set<String> whole = new java.util.HashSet<>();
        for (Claim c : claims) {
            if (c instanceof Claim.Table t) {
                whole.add(t.table());
            }
        }
        long n = 0;
        for (String t : whole) {
            n += count(Shard.table(schema, t).id(), new byte[0], null, at, settings.rows() + 1 - n);
        }
        for (Claim c : claims) {
            if (c instanceof Claim.Rows r && !whole.contains(r.table())) {
                n += r.ids().size();
            } else if (c instanceof Claim.Subtree(String table, Id root)) {
                Catalog.Table t = Shard.table(schema, table);
                byte[] key = storageKey(t, root, at);
                for (Catalog.Table s : below(schema, t)) {
                    if (!whole.contains(s.def().name())) {
                        n += count(s.id(), key, Keys.prefixEnd(key), at, settings.rows() + 1 - n);
                    }
                }
            }
        }
        return n;
    }

    private long count(int objectId, byte[] from, byte[] to, Timestamp at, long most) {
        long n = 0;
        try (VersionStore.Cursor c = shard.store.scan(objectId, from, to, at)) {
            while (n < most && c.next()) {
                n++;
            }
        } catch (IOException e) {
            throw new EngineException("counting what a claim covers", e);
        }
        return n;
    }

    // ---- while open ----

    /** Its transaction reads at {@code snapshot} from now on, which holds back the horizon until it ends. */
    void reads(Open p, Timestamp snapshot) {
        synchronized (p) {
            check(p);
            p.snapshot = snapshot;
            shard.opened(snapshot);
        }
    }

    /** Refuses to go on if it has been ended, or is past its age, which ends it. */
    void alive(Open p) {
        boolean old;
        synchronized (p) {
            check(p);
            old = p.state == State.OPEN && past(p);
        }
        if (old) {
            end(p, aged());
            synchronized (p) {
                check(p);
            }
        }
    }

    private static void check(Open p) {
        if (p.state == State.ENDED) {
            throw new EngineException("the priority transaction has ended: " + (p.why == null ? "closed" : p.why));
        }
    }

    private boolean past(Open p) {
        return shard.hlc.physical().nowMicros() - p.begun.wallMicros() >= settings.ageMicros();
    }

    private String aged() {
        return "it was open longer than knowledge.priority.age, " + settings.ageMicros() / 1_000_000.0 + " s";
    }

    /** Asks the sequencer for more claims, and waits for its answer. */
    ClaimRequest.Grant claim(Open p, Timestamp snapshot, List<ClaimRequest.Want> wants) {
        CompletableFuture<ClaimRequest.Grant> answer;
        synchronized (p) {
            check(p);
            answer = leader.sequencer.claim(new ClaimRequest(p.id, snapshot, shard.hlc.current(), wants));
        }
        try {
            return answer.get(shard.settings.waitMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting for claims", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof NotLeader n) {
                throw n;
            }
            throw new EngineException("claiming failed: " + e.getCause(), e.getCause());
        } catch (TimeoutException e) {
            throw new EngineException("no answer to a claim in " + shard.settings.waitMillis()
                    + " ms; is the shard being driven?", e);
        }
    }

    /** Refuses a claim of {@code more} rows past the budget, which ends it. */
    void budget(Open p, long more) {
        if (p.rows + more > settings.rows()) {
            String why = over(p.rows + more);
            end(p, why);
            throw new EngineException("the priority transaction has ended: " + why);
        }
    }

    // ---- ending ----

    /** It is about to be sent to the sequencer: from here on only its commit ends it. */
    void committing(Open p) {
        alive(p);
        synchronized (p) {
            check(p);
            p.state = State.COMMITTING;
        }
    }

    /** Its own transaction ended it: it committed, was refused or was closed. Does nothing if it has ended already. */
    void finished(Open p, String how, boolean committed) {
        synchronized (p) {
            if (p.state == State.ENDED) {
                return;
            }
            close(p, how, !committed);          // the sequencer released a committed one's claims as it accepted it
        }
        ended(p, how);
    }

    /**
     * Ends it from outside, unless it is committing or has ended. Its transaction's next call throws, saying
     * {@code why}; {@code null} for one that never began.
     *
     * @return whether this ended it
     */
    boolean end(Open p, String why) {
        synchronized (p) {
            if (p.state != State.OPEN) {
                return false;
            }
            close(p, why, true);
        }
        if (why != null) {
            ended(p, why);
        }
        return true;
    }

    private void close(Open p, String why, boolean release) {
        p.state = State.ENDED;
        p.why = why;
        if (release) {
            leader.sequencer.release(p.id);
        }
        if (p.snapshot != null) {
            shard.closed(p.snapshot);
        }
        open.remove(p.id);
    }

    private void ended(Open p, String how) {
        shard.audit.record(p.role, null, SecurityEvent.PRIORITY_ENDED, p.id + ": " + how);
    }

    /**
     * Ends the one with {@code id}, as {@code by} asked.
     *
     * @return whether it was open; one that is committing is not ended
     */
    boolean end(long id, String by) {
        Open p = open.get(id);
        return p != null && end(p, "ended by " + by);
    }

    /** Ends those past their age. */
    boolean step() {
        boolean any = false;
        for (Iterator<Map.Entry<Long, Open>> it = open.entrySet().iterator(); it.hasNext(); ) {
            Open p = it.next().getValue();
            if (past(p)) {
                any |= end(p, aged());
            }
        }
        return any;
    }

    /** Those open now, the first to begin first. */
    List<PriorityInfo> list() {
        List<PriorityInfo> out = new ArrayList<>();
        for (Open p : open.values()) {
            Timestamp snapshot;
            synchronized (p) {
                snapshot = p.snapshot;
            }
            out.add(new PriorityInfo(p.id, p.role, p.begun, snapshot, p.rows, p.bytes, false));
        }
        return out;
    }
}
