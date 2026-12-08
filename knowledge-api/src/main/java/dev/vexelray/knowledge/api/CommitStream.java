package dev.vexelray.knowledge.api;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Streamed micro-commits (architecture.md §7.2; slice 5 plan C-10, C-12): small independent commits, sent one after
 * another without waiting for each outcome. Each is a whole write set, atomic on its own; the stream as a whole is not.
 * Each is validated and ranked like any commit, at the engine's snapshot when it arrives, and its outcome arrives on
 * its future, in the order commits end, durable as a synchronous commit's is.
 *
 * <pre>{@code
 * try (CommitStream s = engine.stream()) {
 *     for (Item i : items) {
 *         s.send(List.of(Write.put("item", s.newId("item"), Row.of(i.name())))).thenAccept(this::record);
 *     }
 * }
 * }</pre>
 *
 * <p><b>In flight.</b> At most {@link #INFLIGHT} commits are open without an outcome, from all of an engine's streams
 * over one link, or from one stream in process; {@link #send} waits for one to end before it sends another.
 *
 * <p><b>Over a link</b> (C-6). Every micro-commit carries an idempotency key, the caller's or one the client makes. A
 * commit whose outcome the link lost is sent again, whole, by its key, once the link is back: it is applied once, and
 * its future has its first outcome. One sent too long before to be resent (half the server's idempotency window) fails
 * as unknown.
 *
 * <p>Thread-safe: any thread may send.
 */
public interface CommitStream extends AutoCloseable {

    /** How many commits may be open at once without an outcome: {@code knowledge.stream.inflight} (C-12). */
    int INFLIGHT = 1_000;

    /**
     * Sends a micro-commit of {@code writes}, and answers the future of its outcome. A write the engine refuses, such
     * as a row that does not fit its table, fails the future with an {@link EngineException}, and nothing of the commit
     * is applied.
     *
     * @param options its idempotency key, if the caller chooses one; a micro-commit takes no stamp (C-12)
     * @throws EngineException if the stream is closed, the writes are empty, a stamp is given, or no commit in flight
     *                         ends before the engine's deadline
     */
    default CompletableFuture<Outcome> send(List<Write> writes, CommitOptions options) {
        return send(null, writes, options);
    }

    /** Sends a micro-commit with no key of the caller's: {@link #send(List, CommitOptions)}. */
    default CompletableFuture<Outcome> send(List<Write> writes) {
        return send(writes, CommitOptions.none());
    }

    /**
     * Sends a micro-commit validated at {@code snapshot} (C-10): it conflicts, as a transaction begun there would, with
     * any commit after {@code snapshot} that wrote a row it writes. So a consumer of a changefeed that writes back at
     * the feed's last watermark, the state it holds, is refused if a row changed since it saw it. Otherwise as
     * {@link #send(List, CommitOptions)}.
     *
     * @param snapshot a timestamp the engine has applied, such as a changefeed's watermark, no further back than the
     *                 engine's deadline X; null for the engine's snapshot when the commit arrives
     * @throws EngineException as {@link #send(List, CommitOptions)} throws; the future fails if the snapshot is above
     *                         what the engine has applied, or too old
     */
    CompletableFuture<Outcome> send(Timestamp snapshot, List<Write> writes, CommitOptions options);

    /**
     * A new ID for a row of {@code table}, allocated now, as {@link Txn#insert} allocates one. Over a link it is taken
     * from a block the client holds (C-11), so it costs no round trip unless the block is empty. One not written is a
     * gap, as an abort's is.
     *
     * @throws EngineException if the table does not exist, or is an extension's
     */
    Id newId(String table);

    /** How many of this stream's commits are open without an outcome. */
    int inFlight();

    /** Sends no more. Commits already sent still end, and their futures still complete. */
    @Override
    void close();
}
