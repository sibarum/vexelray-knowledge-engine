package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.security.SecurityEvent;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.time.Hlc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * The security audit (M6 plan A-14): the rows of {@code $audit}, written, read and pruned.
 *
 * <p>A record is keyed by its time and a sequence number, so the keys sort as time does. A change to roles or grants
 * writes its record in its own commit ({@link #row}), so the two are durable together. Any other record, a login or
 * a privilege's use, is queued here and rides in the sequencer's next force as the ID generator's rows do
 * ({@link Sequencer.SystemWriter}): a crash before that force loses it, with nothing else of the event made durable
 * since. {@link #read} answers the queued ones too, so a record is read as soon as it is made.
 *
 * <p>{@link #prune} is the step that deletes what is older than the retention, a bounded batch at a time. It is called
 * with the compactor's step, which runs periodically.
 */
public final class SecurityAudit implements Sequencer.SystemWriter {

    /** A row's format. */
    static final int FORMAT = 1;
    /** The most rows one {@link #prune} deletes. */
    static final int PRUNE_BATCH = 1_000;

    private final VersionStore store;
    private final Hlc hlc;
    private final SecurityAuditSettings settings;
    private Runnable wake = () -> { };
    /** Queued rows, by key; a null value is a deletion. */
    private final TreeMap<byte[], byte[]> queued = new TreeMap<>(Arrays::compareUnsigned);
    /** What {@link #take} gave and is not yet known to be applied. A key is taken again only after that. */
    private final TreeMap<byte[], byte[]> taken = new TreeMap<>(Arrays::compareUnsigned);
    private int sequence;
    /** How often its leader has stopped. */
    private int stops;

    SecurityAudit(VersionStore store, Hlc hlc, SecurityAuditSettings settings) {
        this.store = store;
        this.hlc = hlc;
        this.settings = settings;
    }

    /** Sets what is told when a record is queued: the sequencer's wake, since it rides in the next force. */
    void wake(Runnable wake) {
        this.wake = wake;
    }

    public SecurityAuditSettings settings() {
        return settings;
    }

    /** Records an event now: queued, written with the next force. */
    public void record(String role, String peer, String event, String detail) {
        CommitRecord.Write w = row(role, peer, event, detail);
        synchronized (this) {
            queued.put(w.key(), w.value());
        }
        wake.run();
    }

    /**
     * Records an event, and waits until it is committed and applied.
     *
     * @return whether it was, within {@code millis} and by this leader; if not it may be yet
     */
    boolean keep(String role, String event, String detail, long millis) {
        CommitRecord.Write w = row(role, null, event, detail);
        long until = System.nanoTime() + millis * 1_000_000;
        int began;
        synchronized (this) {
            queued.put(w.key(), w.value());
            began = stops;
        }
        wake.run();
        synchronized (this) {
            while (queued.containsKey(w.key()) || taken.containsKey(w.key())) {
                long left = (until - System.nanoTime()) / 1_000_000;
                if (left <= 0 || stops != began) {
                    queued.remove(w.key());         // it did not come to what it records
                    return false;
                }
                try {
                    wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    /** The row of an event now, for a commit to write with what it records. */
    public CommitRecord.Write row(String role, String peer, String event, String detail) {
        Timestamp at = hlc.now();
        int seq;
        synchronized (this) {
            seq = sequence++;
        }
        byte[] key = new byte[Timestamp.BYTES + 4];
        at.writeTo(key, 0);
        key[Timestamp.BYTES] = (byte) (seq >>> 24);
        key[Timestamp.BYTES + 1] = (byte) (seq >>> 16);
        key[Timestamp.BYTES + 2] = (byte) (seq >>> 8);
        key[Timestamp.BYTES + 3] = (byte) seq;
        return new CommitRecord.Write(SystemObjects.AUDIT, key, encode(role, peer, event, detail));
    }

    /** The records from {@code from} up to {@code to}, oldest first: those stored, and those queued. */
    public List<SecurityEvent> read(Timestamp from, Timestamp to) {
        byte[] lo = (from == null ? Timestamp.ZERO : from).toBytes();
        byte[] hi = (to == null ? Timestamp.MAX : to).toBytes();
        TreeMap<byte[], byte[]> rows = new TreeMap<>(Arrays::compareUnsigned);
        try (VersionStore.Cursor c = store.scan(SystemObjects.AUDIT, lo, hi, Timestamp.MAX)) {
            while (c.next()) {
                rows.put(c.key(), c.value());
            }
        } catch (IOException e) {
            throw new EngineException("reading the security audit", e);
        }
        synchronized (this) {
            overlay(rows, taken, lo, hi);
            overlay(rows, queued, lo, hi);
        }
        List<SecurityEvent> events = new ArrayList<>(rows.size());
        for (Map.Entry<byte[], byte[]> e : rows.entrySet()) {
            events.add(decode(e.getKey(), e.getValue()));
        }
        return events;
    }

    private static void overlay(TreeMap<byte[], byte[]> rows, TreeMap<byte[], byte[]> over, byte[] lo, byte[] hi) {
        for (Map.Entry<byte[], byte[]> e : over.subMap(lo, true, hi, false).entrySet()) {
            if (e.getValue() == null) {
                rows.remove(e.getKey());
            } else {
                rows.put(e.getKey(), e.getValue());
            }
        }
    }

    /**
     * One step of pruning: queues the deletion of up to {@link #PRUNE_BATCH} records older than the retention.
     *
     * @return whether it queued any, so a driver steps again for the rest
     */
    public boolean prune() throws IOException {
        long wall = hlc.physical().nowMicros() - settings.retentionMicros();
        if (wall <= 0) {
            return false;
        }
        Timestamp cutoff = new Timestamp(wall, 0);
        Set<ByteKey> pending = new HashSet<>();
        synchronized (this) {
            for (Map.Entry<byte[], byte[]> e : queued.entrySet()) {
                if (e.getValue() == null) {
                    pending.add(new ByteKey(e.getKey()));
                }
            }
            for (Map.Entry<byte[], byte[]> e : taken.entrySet()) {
                if (e.getValue() == null) {
                    pending.add(new ByteKey(e.getKey()));
                }
            }
        }
        List<byte[]> old = new ArrayList<>();
        try (VersionStore.Cursor c = store.scan(SystemObjects.AUDIT, new byte[0], cutoff.toBytes(), Timestamp.MAX)) {
            while (old.size() < PRUNE_BATCH && c.next()) {
                if (!pending.contains(new ByteKey(c.key()))) {
                    old.add(c.key());
                }
            }
        }
        if (old.isEmpty()) {
            return false;
        }
        synchronized (this) {
            for (byte[] k : old) {
                queued.put(k, null);
            }
        }
        wake.run();
        return true;
    }

    private record ByteKey(byte[] bytes) {
        @Override
        public boolean equals(Object o) {
            return o instanceof ByteKey k && Arrays.equals(bytes, k.bytes);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(bytes);
        }
    }

    /** What {@code change} does, for its record: never a verifier or a token's secret. */
    public static String describe(dev.vexelray.knowledge.api.security.SecurityChange change) {
        return switch (change) {
            case dev.vexelray.knowledge.api.security.SecurityChange.CreateRole c -> "create role " + role(c.role());
            case dev.vexelray.knowledge.api.security.SecurityChange.AlterRole c -> "alter role " + role(c.role());
            case dev.vexelray.knowledge.api.security.SecurityChange.DropRole c -> "drop role " + c.role();
            case dev.vexelray.knowledge.api.security.SecurityChange.AddMember c ->
                    "add member " + c.member() + " to " + c.role();
            case dev.vexelray.knowledge.api.security.SecurityChange.RemoveMember c ->
                    "remove member " + c.member() + " from " + c.role();
            case dev.vexelray.knowledge.api.security.SecurityChange.AddGrant c -> "grant " + grant(c.grant());
            case dev.vexelray.knowledge.api.security.SecurityChange.RemoveGrant c -> "revoke " + grant(c.grant());
            case dev.vexelray.knowledge.api.security.SecurityChange.CreatePolicy c ->
                    "create policy " + c.policy().table() + "." + c.policy().name() + " on " + c.policy().action();
            case dev.vexelray.knowledge.api.security.SecurityChange.DropPolicy c ->
                    "drop policy " + c.table() + "." + c.name();
            case dev.vexelray.knowledge.api.security.SecurityChange.SetRowSecurity c ->
                    "row security " + (c.on() ? "on" : "off") + " for " + c.table();
            case dev.vexelray.knowledge.api.security.SecurityChange.SetPassword c -> "set the password of " + c.role();
            case dev.vexelray.knowledge.api.security.SecurityChange.ClearPassword c ->
                    "clear the password of " + c.role();
            case dev.vexelray.knowledge.api.security.SecurityChange.CreateToken c ->
                    "create token " + c.id() + " for " + c.role();
            case dev.vexelray.knowledge.api.security.SecurityChange.RevokeToken c -> "revoke token " + c.id();
        };
    }

    private static String role(dev.vexelray.knowledge.api.security.Role r) {
        return r.name() + " (" + (r.login() ? "login" : "no login") + (r.locked() ? ", locked" : "")
                + ", privileges " + r.privileges().stream().map(Enum::name).sorted().toList()
                + ", stream.inflight " + r.streamInflight() + ", sessions.max " + r.sessionsMax() + ")";
    }

    private static String grant(dev.vexelray.knowledge.api.security.Grant g) {
        return g.action() + " on " + g.table() + (g.column() == null ? "" : "." + g.column()) + " to " + g.role();
    }

    // ---- riding in the sequencer's forces ----

    @Override
    public synchronized boolean wants() {
        return !queued.isEmpty();
    }

    @Override
    public synchronized Sequencer.Riding take() {
        List<CommitRecord.Write> rows = new ArrayList<>(queued.size());
        for (Map.Entry<byte[], byte[]> e : queued.entrySet()) {
            rows.add(new CommitRecord.Write(SystemObjects.AUDIT, e.getKey(), e.getValue()));
            taken.put(e.getKey(), e.getValue());
        }
        queued.clear();
        return new Sequencer.Riding(rows, () -> applied(rows));
    }

    private synchronized void applied(List<CommitRecord.Write> rows) {
        for (CommitRecord.Write w : rows) {
            taken.remove(w.key());
        }
        notifyAll();
    }

    /**
     * After its leader stopped: queues again what was taken and may never be committed. If it was, the same rows are
     * written once more.
     */
    synchronized void again() {
        for (Map.Entry<byte[], byte[]> e : taken.entrySet()) {
            if (!queued.containsKey(e.getKey())) {
                queued.put(e.getKey(), e.getValue());
            }
        }
        taken.clear();
        stops++;
        notifyAll();
    }

    // ---- rows ----

    /** A record's row, format 1: its role, whether a peer follows and the peer, its event and its detail. */
    static byte[] encode(String role, String peer, String event, String detail) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, FORMAT);
        text(out, role);
        out.writeByte(peer == null ? 0 : 1);
        if (peer != null) {
            text(out, peer);
        }
        text(out, event);
        text(out, detail);
        return out.toByteArray();
    }

    static SecurityEvent decode(byte[] key, byte[] row) {
        try {
            if (key.length != Timestamp.BYTES + 4) {
                throw new StoreCorruptedException("an $audit key of " + key.length + " bytes");
            }
            ByteReader in = new ByteReader(row);
            long format = Varint.read(in);
            if (format != FORMAT) {
                throw new StoreCorruptedException("an $audit row has format " + format);
            }
            String role = text(in);
            String peer = in.readByte() == 1 ? text(in) : null;
            String event = text(in);
            String detail = text(in);
            if (in.hasRemaining()) {
                throw new StoreCorruptedException("bytes after an $audit row");
            }
            return new SecurityEvent(Timestamp.readFrom(key, 0), role, peer, event, detail);
        } catch (StoreCorruptedException e) {
            throw new EngineException("the security audit: " + e.getMessage(), e);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new EngineException("the security audit: an $audit row: " + e.getMessage(), e);
        }
    }

    private static void text(ByteWriter out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    private static String text(ByteReader in) {
        return new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8);
    }
}
