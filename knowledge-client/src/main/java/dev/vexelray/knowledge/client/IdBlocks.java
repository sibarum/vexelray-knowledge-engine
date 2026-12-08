package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiFunction;

/**
 * The client's blocks of new IDs, a block per table (slice 5 plan C-11). An insert or a new reference takes the next
 * ID of its table's block, with no round trip. Once half a block is taken, the next is asked for, so a steady stream
 * of inserts rarely waits; only an empty block waits, for the one asked for.
 *
 * <p>A block is consumed or abandoned, never returned. The server keeps no lease: an ID it allocated is unused until
 * written, whichever session writes it, so a block outlives a lost link. One forgotten, as when the schema changes, is
 * a gap, as an abort's is.
 *
 * <p>Thread-safe.
 */
final class IdBlocks {

    /** The IDs a block holds by default. */
    static final int BLOCK = 256;

    /** A table's block: the IDs not yet taken, and the next block, once asked for. */
    private static final class Block {
        final ArrayDeque<Id> ids = new ArrayDeque<>();
        CompletableFuture<List<Id>> next;
    }

    private final BiFunction<String, Integer, CompletableFuture<List<Id>>> ask;
    private final int size;
    private final long withinMillis;
    private final Map<String, Block> blocks = new HashMap<>();      // guarded by this
    private long asked;                                              // guarded by this

    /**
     * Blocks of {@code size} IDs, asked for with {@code ask(table, count)}; an empty block waits at most
     * {@code withinMillis} for the next.
     */
    IdBlocks(BiFunction<String, Integer, CompletableFuture<List<Id>>> ask, int size, long withinMillis) {
        if (size < 2) {
            throw new IllegalArgumentException("a block of at least 2 IDs, not " + size);
        }
        this.ask = ask;
        this.size = size;
        this.withinMillis = withinMillis;
    }

    /**
     * The next new ID of {@code table}: from its block, asking for the next block once half of it is taken, and
     * waiting only if it is empty.
     *
     * @throws EngineException if the server refuses the block, as for a table that does not exist, or none comes in
     *                         time
     */
    Id take(String table) {
        while (true) {
            CompletableFuture<List<Id>> waitFor;
            synchronized (this) {
                Block b = blocks.computeIfAbsent(table, t -> new Block());
                if (b.next != null && b.next.isDone()) {
                    try {
                        fill(b, table);
                    } catch (EngineException x) {
                        if (b.ids.isEmpty()) {
                            throw x;
                        }
                        // a block asked for ahead was refused: this one still has IDs, and the next take asks again
                    }
                }
                Id id = b.ids.pollFirst();
                if (b.ids.size() <= size / 2 && b.next == null) {
                    b.next = ask.apply(table, size);
                    asked++;
                }
                if (id != null) {
                    return id;
                }
                waitFor = b.next;
            }
            await(waitFor);
        }
    }

    /** Takes the block asked for into {@code b}; one refused is thrown, and asked for again by the next take. */
    private void fill(Block b, String table) {
        CompletableFuture<List<Id>> done = b.next;
        b.next = null;
        List<Id> ids;
        try {
            ids = done.getNow(null);
        } catch (RuntimeException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw cause instanceof EngineException x ? new EngineException(x.getMessage(), x)
                    : new EngineException("no block of IDs for " + table + ": " + cause, cause);
        }
        b.ids.addAll(ids);
    }

    private void await(CompletableFuture<List<Id>> next) {
        try {
            next.get(withinMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting for a block of IDs", e);
        } catch (ExecutionException e) {
            // taken, and thrown, by the next round's fill
        } catch (TimeoutException e) {
            throw new EngineException("no block of IDs within " + withinMillis + " ms", e);
        }
    }

    /** Forgets every block: the IDs not taken are gaps. For a schema changed, whose tables may be new. */
    synchronized void forget() {
        blocks.clear();
    }

    /** How many blocks have been asked for. */
    synchronized long asked() {
        return asked;
    }
}
