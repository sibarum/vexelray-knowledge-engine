package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Timestamp;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Waiting for an asynchronous embedding version (slice 6 plan P-13, P-14): until it is covered to a timestamp, or until
 * it is known whether its backfill is done. The coverage step ends it. Nothing waits on a thread but {@link #get}, so a
 * server holds none for it: it asks to be told ({@link #whenOver}), and gives up at a time of its own.
 */
public final class CoverageWait {

    private final Coverages of;
    final String key;
    final Timestamp at;
    /** Whether it waits to know if the backfill is done, rather than for a coverage. */
    final boolean filling;
    /** Completed with {@code ""} once met, or with why it never will be. */
    final CompletableFuture<String> over = new CompletableFuture<>();

    CoverageWait(Coverages of, String key, Timestamp at, boolean filling) {
        this.of = of;
        this.key = key;
        this.at = at;
        this.filling = filling;
    }

    /** Runs {@code then} once it is over, on the thread that ends it, or here if it is over already. */
    public void whenOver(Runnable then) {
        over.whenComplete((why, x) -> then.run());
    }

    /** Ends the wait: {@code ""} if it is met, and otherwise why it is not, which may be that it took too long. */
    public String end() {
        if (over.cancel(false)) {
            return of.late(this);
        }
        return over.isCancelled() ? of.late(this) : over.join();
    }

    /** Waits at most {@code millis}, and ends it. */
    String get(long millis) {
        try {
            over.get(millis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            over.cancel(false);
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting for embedding " + key + "'s coverage", e);
        } catch (TimeoutException | ExecutionException e) {
            // ended below, as late
        }
        return end();
    }
}
