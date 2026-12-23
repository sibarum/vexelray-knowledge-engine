package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.NotLeader;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.Version;
import dev.vexelray.knowledge.storage.store.VersionStore;
import dev.vexelray.knowledge.time.PhysicalClock;

import java.io.IOException;
import java.util.List;

/**
 * The shard's entity-ID generator (slice 1 plan §4, architecture.md §3.4): 48-bit millisecond timestamp, 16-bit
 * classifier, 16-bit generator id, 16-bit sequence. A sequence used up within a millisecond borrows the next one.
 *
 * <p><b>Never twice.</b> It issues IDs only up to a millisecond it has durably reserved, a row of {@code $generator}
 * holding the generator's id and the reservation. Reservations ride in the sequencer's forces, renewed well before
 * they run out; on recovery it resumes above the last reservation, so no ID is issued twice, including one handed to a
 * transaction that aborted and so appears nowhere. If allocation outruns the reservation it waits for the next force.
 * It belongs to a leader, and ends with it. Thread-safe.
 */
public final class IdGenerator implements Sequencer.SystemWriter {

    /** How far ahead a reservation reaches, in milliseconds. */
    static final long RESERVE_MILLIS = 10_000;

    /** A reservation is renewed once less than this is left of it. */
    static final long RENEW_MILLIS = 5_000;

    private static final byte[] ROW = Keys.encode(List.of(ColumnType.INT4), List.of(0));
    private static final List<ColumnType> TYPES = List.of(ColumnType.INT4, ColumnType.INT8);

    private final PhysicalClock clock;
    private final int generator;
    private final long waitMillis;
    private long reserved;
    private long renewing = -1;
    private long lastMillis;
    private int sequence;
    private NotLeader stopped;

    private IdGenerator(PhysicalClock clock, int generator, long reserved, long waitMillis) {
        this.clock = clock;
        this.generator = generator;
        this.reserved = reserved;
        this.waitMillis = waitMillis;
        this.lastMillis = reserved;            // resume above everything the last reservation allowed
        this.sequence = Id.MAX_96_BIT_FIELD;   // so the next ID borrows the millisecond after it
    }

    /**
     * The generator recorded in {@code store}, or generator {@code generatorId} if there is none. It has nothing
     * reserved: it wants to write from the start, and allocates once that is committed. The sequencer it writes through
     * must stamp above every row in the store, so that its newest row is its last.
     *
     * @param waitMillis how long an allocation that outruns the reservation waits for the next one
     */
    public static IdGenerator open(VersionStore store, PhysicalClock clock, int generatorId, long waitMillis)
            throws IOException {
        if (generatorId < 0 || generatorId > Id.MAX_96_BIT_FIELD) {
            throw new IllegalArgumentException("generator " + generatorId);
        }
        int id = generatorId;
        long reserved = -1;
        Version newest = store.version(SystemObjects.GENERATOR, ROW, Timestamp.MAX);
        if (newest != null && !newest.isTombstone()) {
            try {
                Row r = RowCodec.decode(TYPES, newest.value());
                id = (Integer) r.get(0);
                reserved = (Long) r.get(1);
            } catch (MalformedException e) {
                throw new StoreCorruptedException("the $generator row: " + e.getMessage());
            }
        }
        return new IdGenerator(clock, id, reserved, waitMillis);
    }

    private volatile Runnable renewal = () -> { };

    /**
     * Sets what is told when an allocation finds the reservation due for renewal (slice R plan §6.1): the sequencer's
     * wake, since the renewal rides in its next force. A reservation runs low with time, not with work queued, but it
     * matters only to an allocation, so the allocation tells. Called holding this generator's lock; must not block.
     */
    public void renewal(Runnable renewal) {
        this.renewal = renewal;
    }

    /** This shard's generator id. */
    public int id() {
        return generator;
    }

    /**
     * A new entity ID for a row of the table whose catalog id is {@code classifier}.
     *
     * @throws EngineException if the reservation could not be renewed in time, or its leader leads no more
     */
    public synchronized Id next(int classifier) {
        if (stopped != null) {
            throw stopped;
        }
        long millis = Math.max(nowMillis(), lastMillis);
        int seq = 0;
        if (millis == lastMillis) {
            seq = sequence + 1;
            if (seq > Id.MAX_96_BIT_FIELD) {
                millis++;                       // sequence exhausted: borrow the next millisecond
                seq = 0;
            }
        }
        if (wants()) {
            renewal.run();
        }
        long deadline = System.nanoTime() + waitMillis * 1_000_000L;
        while (millis > reserved) {
            long left = deadline - System.nanoTime();
            if (left <= 0) {
                throw new EngineException("the ID generator's reservation was not renewed in time");
            }
            try {
                wait(Math.max(1, left / 1_000_000L));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new EngineException("interrupted waiting for the ID generator's reservation", e);
            }
            if (stopped != null) {
                throw stopped;
            }
        }
        lastMillis = millis;
        sequence = seq;
        return Id.of(millis, classifier, generator, seq);
    }

    /** How far the generator has durably reserved, in milliseconds since the epoch. */
    public synchronized long reservedUntil() {
        return reserved;
    }

    @Override
    public synchronized boolean wants() {
        return renewing < 0 && reserved - Math.max(nowMillis(), lastMillis) < RENEW_MILLIS;
    }

    @Override
    public synchronized Sequencer.Riding take() {
        if (!wants()) {
            return Sequencer.Riding.NONE;
        }
        renewing = Math.max(nowMillis(), lastMillis) + RESERVE_MILLIS;
        return new Sequencer.Riding(List.of(row(renewing)), this::renewed);
    }

    private synchronized void renewed() {
        reserved = Math.max(reserved, renewing);
        renewing = -1;
        notifyAll();
    }

    /** Issues nothing more: every allocation from now on, and any waiting, is refused with {@code why}. */
    synchronized void stop(NotLeader why) {
        stopped = why;
        notifyAll();
    }

    private CommitRecord.Write row(long until) {
        return new CommitRecord.Write(SystemObjects.GENERATOR, ROW, RowCodec.encode(TYPES, Row.of(generator, until)));
    }

    private long nowMillis() {
        return clock.nowMicros() / 1000;
    }
}
