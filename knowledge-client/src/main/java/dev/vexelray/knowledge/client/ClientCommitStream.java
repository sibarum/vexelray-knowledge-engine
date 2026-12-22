package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.Stream;
import dev.vexelray.knowledge.wire.Streamed;
import dev.vexelray.knowledge.wire.WriteSpec;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Micro-commits over the link (slice 5 plan C-10): each a {@link Stream} of its whole write set and its key, sent
 * without waiting, its outcome completing its future when its {@link Streamed} arrives. The engine's
 * {@link ClientEngine#streaming} permits bound those open, from every stream of it, at the session's limit (C-12).
 *
 * <p>A lost link sends each commit still open again, whole, under its key ({@link ClientLink}), so each is applied once.
 */
final class ClientCommitStream implements CommitStream {

    private final ClientEngine engine;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger open = new AtomicInteger();

    ClientCommitStream(ClientEngine engine) {
        this.engine = engine;
    }

    @Override
    public CompletableFuture<Outcome> send(Timestamp snapshot, List<Write> writes, CommitOptions options) {
        if (closed.get()) {
            throw new EngineException("the stream is closed");
        }
        if (writes == null || writes.isEmpty()) {
            throw new EngineException("a micro-commit of no writes");
        }
        CommitOptions o = options == null ? CommitOptions.none() : options;
        if (o.stamp() != null) {
            throw new EngineException("a micro-commit takes no stamp: it commits at the engine's timestamp");
        }
        List<WriteSpec> specs;
        try {
            specs = encode(writes);
        } catch (EngineException e) {
            return CompletableFuture.failedFuture(e);
        }
        byte[] key = o.idempotencyKey() != null ? o.idempotencyKey() : engine.newKey();
        long within = engine.within;
        try {
            if (!engine.streaming.tryAcquire(within, TimeUnit.MILLISECONDS)) {
                throw new EngineException(INFLIGHT + " micro-commits in flight, and none ended within " + within
                        + " ms");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting for a micro-commit in flight to end", e);
        }
        open.incrementAndGet();
        CompletableFuture<Record> reply;
        try {
            reply = engine.link.send(id -> new Stream(id, within, key, Specs.stamp(snapshot), specs));
        } catch (RuntimeException e) {
            ended();
            throw e;
        }
        return reply.whenComplete((r, x) -> ended())
                .thenApply(r -> engine.saw(Specs.outcome(((Streamed) r).outcome())));
    }

    private void ended() {
        open.decrementAndGet();
        engine.streaming.release();
    }

    /** Each write as the wire carries it, its row checked against its table as an insert's is. */
    private List<WriteSpec> encode(List<Write> writes) {
        List<WriteSpec> out = new ArrayList<>(writes.size());
        for (Write w : writes) {
            if (w == null) {
                throw new EngineException("a null write");
            }
            if (w.vector() != null) {
                throw new EngineException("a vector is not sent over a link yet");
            }
            if (w.deletes()) {
                out.add(new WriteSpec(w.table(), Specs.id(w.id()), null));
                continue;
            }
            TableDef t = engine.tableNamed(w.table());
            try {
                t.check(w.row());
                out.add(new WriteSpec(w.table(), Specs.id(w.id()), Specs.row(t.types(), w.row())));
            } catch (IllegalArgumentException e) {
                throw new EngineException(e.getMessage(), e);
            }
        }
        return out;
    }

    @Override
    public Id newId(String table) {
        return engine.ids.take(table);
    }

    @Override
    public int inFlight() {
        return open.get();
    }

    @Override
    public void close() {
        closed.set(true);
    }
}
