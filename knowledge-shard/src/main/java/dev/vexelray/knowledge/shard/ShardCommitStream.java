package dev.vexelray.knowledge.shard;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.Write;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Micro-commits in process (architecture.md §7.2): each is a transaction at the engine's snapshot now, or at the
 * applied timestamp its sender gives ({@link dev.vexelray.knowledge.txn.Shard#beginApplied}), its writes
 * applied as {@link Txn#update} and {@link Txn#delete} apply them, committed without waiting. At most
 * {@link CommitStream#INFLIGHT} are open at once; a send waits for one to end.
 */
final class ShardCommitStream implements CommitStream {

    /** How long a send waits for a commit in flight to end, as a client's call waits for its reply. */
    static final long WAIT_MILLIS = 60_000;

    private final ShardEngine engine;
    private final Semaphore open = new Semaphore(INFLIGHT);
    private final AtomicBoolean closed = new AtomicBoolean();

    ShardCommitStream(ShardEngine engine) {
        this.engine = engine;
    }

    /**
     * Applies {@code writes} to {@code t}: each a write of its whole row, whether or not it exists, or a delete. What
     * a server does with a client's micro-commit too.
     */
    static void apply(Txn t, List<Write> writes) {
        for (Write w : writes) {
            if (w.deletes()) {
                t.delete(w.table(), w.id());
            } else {
                t.update(w.table(), w.id(), w.row());
            }
        }
    }

    /** Checks what a micro-commit may carry: some writes, and no stamp (C-12). */
    static void check(List<Write> writes, CommitOptions options) {
        if (writes == null || writes.isEmpty()) {
            throw new EngineException("a micro-commit of no writes");
        }
        if (options != null && options.stamp() != null) {
            throw new EngineException("a micro-commit takes no stamp: it commits at the engine's timestamp");
        }
    }

    @Override
    public CompletableFuture<Outcome> send(Timestamp snapshot, List<Write> writes, CommitOptions options) {
        if (closed.get()) {
            throw new EngineException("the stream is closed");
        }
        check(writes, options);
        try {
            if (!open.tryAcquire(WAIT_MILLIS, TimeUnit.MILLISECONDS)) {
                throw new EngineException(INFLIGHT + " micro-commits in flight, and none ended within "
                        + WAIT_MILLIS + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting for a micro-commit in flight to end", e);
        }
        CompletableFuture<Outcome> out;
        Txn t = null;
        try {
            t = snapshot == null ? engine.begin(TxnOptions.snapshot()) : engine.shard().beginApplied(snapshot);
            apply(t, writes);
            out = t.commitAsync(options == null ? CommitOptions.none() : options);
        } catch (RuntimeException e) {
            if (t != null) {
                t.close();
            }
            out = CompletableFuture.failedFuture(e);
        }
        return out.whenComplete((o, x) -> open.release());
    }

    @Override
    public Id newId(String table) {
        return engine.shard().ids(table, 1).getFirst();
    }

    @Override
    public int inFlight() {
        return INFLIGHT - open.availablePermits();
    }

    @Override
    public void close() {
        closed.set(true);
    }
}
