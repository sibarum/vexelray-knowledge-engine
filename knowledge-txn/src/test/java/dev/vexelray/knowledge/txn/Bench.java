package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.log.LogConfig;
import dev.vexelray.knowledge.storage.store.StoreConfig;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A sequencer on a real version store and the model's clock, with the model's vocabulary: keys are naturals in one
 * object, commits are the model's {@code Commit}s. What the sequencer tests and the differential tests drive.
 */
final class Bench implements AutoCloseable {

    static final int OBJECT = 100;
    static final StoreConfig STORE = new StoreConfig(new LogConfig(4096, 1 << 16), 2048, 256, 3, 2.0, 6);

    final FaultyFileIO io;
    final NatClock clock;
    final SequencerConfig config;
    VersionStore store;
    Sequencer sequencer;

    Bench(long x, long w, long delta) throws IOException {
        this(new FaultyFileIO(), new NatClock(0), new SequencerConfig(x, w, delta, 1000, 1000));
    }

    Bench(FaultyFileIO io, NatClock clock, SequencerConfig config) throws IOException {
        this.io = io;
        this.clock = clock;
        this.config = config;
        this.store = VersionStore.open(io, STORE);
        this.sequencer = Sequencer.open(store, clock, config, Timestamp.ZERO, Sequencer::describeRaw);
    }

    /** Closes the store and opens it again, as a restart would: the clock keeps its value. */
    void restart() throws IOException {
        store.close();
        store = VersionStore.open(io, STORE);
        sequencer = Sequencer.open(store, clock, config, Timestamp.ZERO, Sequencer::describeRaw);
    }

    static byte[] key(long k) {
        return ByteBuffer.allocate(8).putLong(k).array();
    }

    static long key(byte[] k) {
        return ByteBuffer.wrap(k).getLong();
    }

    /** The model's {@code Commit}: id, idempotency key, snapshot, stamp, trusted, priority, keys written. */
    static CommitRequest commit(long id, long idem, long snapshot, long stamp, boolean trusted, boolean priority,
                                long... writes) {
        return commit(id, idem, snapshot, stamp, trusted, priority, List.of(), writes);
    }

    /** The same with guards: {@code {k}} guards key {@code k}, {@code {lo, hi}} the keys {@code lo..hi}. */
    static CommitRequest commit(long id, long idem, long snapshot, long stamp, boolean trusted, boolean priority,
                                List<long[]> guards, long... writes) {
        return commit(0, id, idem, snapshot, stamp, trusted, priority, guards, writes);
    }

    /** The same under the claims of {@code owner}, the model's {@code owner}; 0 for none. */
    static CommitRequest commit(long owner, long id, long idem, long snapshot, long stamp, boolean trusted,
                                boolean priority, List<long[]> guards, long... writes) {
        List<CommitRecord.Write> ws = new ArrayList<>();
        for (long k : writes) {
            ws.add(new CommitRecord.Write(OBJECT, key(k), key(id)));
        }
        List<CommitRequest.ReadItem> gs = new ArrayList<>();
        for (long[] g : guards) {
            gs.add(item(g));
        }
        return new CommitRequest(id, key(idem), NatClock.ts(snapshot), NatClock.ts(stamp), trusted, priority, ws,
                gs, List.of(), List.of(), owner);
    }

    /** The model's {@code ReadItem}: {@code {k}} is key {@code k}, {@code {lo, hi}} the keys {@code lo..hi}. */
    static CommitRequest.ReadItem item(long... g) {
        return g.length == 1 ? new CommitRequest.KeyRead(OBJECT, key(g[0]))
                : new CommitRequest.RangeRead(OBJECT, key(g[0]), key(g[1] + 1));
    }

    static ClaimRequest.Want write(long... item) {
        return new ClaimRequest.Want(item(item), ClaimRequest.Kind.WRITE);
    }

    static ClaimRequest.Want hold(long... item) {
        return new ClaimRequest.Want(item(item), ClaimRequest.Kind.HOLD);
    }

    /** The model's {@code claim}: {@code snapshot} is {@code null} as the transaction begins. */
    ClaimRequest claim(long owner, Long snapshot, ClaimRequest.Want... wants) {
        return new ClaimRequest(owner, snapshot == null ? null : NatClock.ts(snapshot), clock.current(),
                List.of(wants));
    }

    /** Asks for claims in a batch of their own. */
    ClaimRequest.Grant ask(ClaimRequest r) throws IOException {
        return sequencer.decide(List.of(r)).grants().get(r);
    }

    void release(long owner) throws IOException {
        sequencer.decide(List.of(new Sequencer.Release(owner)));
    }

    /** Decides a batch and publishes it: the model's {@code step}. Outcomes by commit id. */
    Map<Long, Outcome> step(CommitRequest... batch) throws IOException {
        Map<Long, Outcome> out = new TreeMap<>();
        for (Sequencer.Decided d : sequencer.prepare(List.of(batch))) {
            out.put(d.request().txnId(), d.outcome());
        }
        sequencer.publish();
        return out;
    }

    /** The newest version of each key in {@code [lo, hi]} at {@code at}, as key to commit timestamp. */
    Map<Long, Long> visible(long lo, long hi, long at) throws IOException {
        Map<Long, Long> out = new TreeMap<>();
        try (VersionStore.Cursor c = store.scan(OBJECT, key(lo), key(hi + 1), NatClock.ts(at))) {
            while (c.next()) {
                out.put(key(c.key()), c.ts().wallMicros());
            }
        }
        return out;
    }

    static Outcome committed(long ts) {
        return new Outcome.Committed(NatClock.ts(ts));
    }

    @Override
    public void close() throws IOException {
        store.close();
    }
}
