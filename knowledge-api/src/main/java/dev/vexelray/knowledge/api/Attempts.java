package dev.vexelray.knowledge.api;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * What every engine's {@link Engine#run} does (slice 7 plan N-10, §6.7): a transaction, run again from the beginning for
 * as long as it certainly was not applied and may do better next time. An engine passes itself, and where it takes new
 * idempotency keys from.
 */
public final class Attempts {

    /** The wait after the first failure, doubled after each up to {@link #LONGEST}; each is taken between half and all. */
    static final Duration SHORTEST = Duration.ofMillis(2);
    static final Duration LONGEST = Duration.ofMillis(500);
    /** An attempt that commits with less than this left waits this long for the answer all the same. */
    static final Duration ANSWER = Duration.ofSeconds(10);

    private final Engine engine;
    private final RunOptions options;
    private final Supplier<byte[]> keys;
    private final long began = System.nanoTime();
    private long pause = SHORTEST.toNanos();
    private int attempts;

    private Attempts(Engine engine, RunOptions options, Supplier<byte[]> keys) {
        this.engine = engine;
        this.options = options;
        this.keys = keys;
    }

    /** Runs {@code work} as {@link Engine#run} says. {@code keys} gives a key nobody has used. */
    public static <T> T run(Engine engine, RunOptions options, Supplier<byte[]> keys, Function<Txn, T> work) {
        return new Attempts(engine, options, keys).run(work);
    }

    private <T> T run(Function<Txn, T> work) {
        while (true) {
            attempts++;
            EngineException why;
            byte[] key = keys.get();
            CompletableFuture<Outcome> committing = null;
            T result = null;
            try (Txn t = engine.begin(options.txn())) {
                result = work.apply(t);
                committing = t.commitAsync(CommitOptions.idempotencyKey(key));
                why = null;
            } catch (SessionLost | NotLeader | WriteRefused e) {
                // Before the commit was sent, so nothing was applied.
                if (e instanceof WriteRefused w && !passes(w.outcome()) || e instanceof NotLeader n && n.inDoubt()) {
                    throw e;
                }
                why = e;
            }
            if (why == null) {
                Outcome o = outcome(committing, key);
                if (o != null && o.committed()) {
                    return result;
                }
                if (o != null && !passes(o)) {
                    throw new WriteRefused("the transaction did not commit", o);
                }
                why = o == null ? new SessionLost("the commit was not applied: its answer was lost before it was decided")
                        : new WriteRefused("the transaction did not commit", o);
            }
            again(why);
        }
    }

    /** Whether the same transaction, begun again, may commit where this one ended as {@code o}. */
    private static boolean passes(Outcome o) {
        return switch (o) {
            case Outcome.Conflict c -> true;
            case Outcome.Claimed c -> true;
            case Outcome.DeadlineExceeded d -> true;
            case Outcome.Duplicate d -> passes(d.original());
            case Outcome.Committed c -> false;
            case Outcome.ConstraintViolated c -> false;
            case Outcome.Stale s -> false;
            case null -> false;
        };
    }

    /** How the commit ended, or null if it was not applied and never will be. */
    private Outcome outcome(CompletableFuture<Outcome> committing, byte[] key) {
        try {
            return committing.get(Math.max(left(), ANSWER.toNanos()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OutcomeUnknown("interrupted waiting for a commit: whether it was applied is not known", e);
        } catch (TimeoutException e) {
            throw unknown("no answer to its commit came in time", e);
        } catch (ExecutionException e) {
            return switch (e.getCause()) {
                case SessionLost s -> null;
                case NotLeader n when !n.inDoubt() -> null;
                case NotLeader n -> settled(key, n);
                case EngineException x -> throw x;
                case Throwable x -> throw new EngineException("the commit failed: " + x, x);
            };
        }
    }

    /** Asks how the commit under {@code key} ended until someone knows, or the time is up. */
    private Outcome settled(byte[] key, NotLeader first) {
        EngineException last = first;
        while (left() > 0) {
            pause();
            try {
                Optional<Outcome> o = engine.settle(key);
                return o.orElse(null);
            } catch (NotLeader | SessionLost e) {
                last = e;
            }
        }
        throw unknown("no replica that leads could say how its commit ended", last);
    }

    private OutcomeUnknown unknown(String why, Throwable cause) {
        return new OutcomeUnknown(why + ", so whether the transaction was applied is not known, and it is not run again",
                cause);
    }

    /** Waits before the next attempt; or gives up, if the time is over. */
    private void again(EngineException why) {
        if (left() <= 0) {
            throw new EngineException("not committed within " + options.within().toMillis() + " ms, in " + attempts
                    + (attempts == 1 ? " attempt" : " attempts") + ", and nothing of it was applied. The last: "
                    + why.getMessage(), why);
        }
        pause();
    }

    private long left() {
        return options.within().toNanos() - (System.nanoTime() - began);
    }

    private void pause() {
        // Between half and all of it, by the clock's last digits, so that two that met do not meet again at once.
        long nanos = pause / 2 + Math.floorMod(System.nanoTime() / 100, pause / 2);
        pause = Math.min(pause * 2, LONGEST.toNanos());
        try {
            TimeUnit.NANOSECONDS.sleep(nanos);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted before the transaction was run again; nothing of it was applied", e);
        }
    }
}
