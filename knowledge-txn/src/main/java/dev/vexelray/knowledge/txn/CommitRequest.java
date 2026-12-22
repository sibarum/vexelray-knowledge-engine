package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.index.UniqueCheck;
import dev.vexelray.knowledge.storage.log.CommitRecord;

import java.util.Arrays;
import java.util.List;

/**
 * A commit as the sequencer receives it: the model's {@code Commit} ({@code proofs/KnowledgeProofs/Model.lean}).
 *
 * @param txnId          the transaction's id: the rank's last tiebreak
 * @param idempotencyKey the client's key, or {@code null}
 * @param snapshot       the snapshot it read at
 * @param stamp          its proposed commit timestamp: a trusted client's own, otherwise the clock when it arrived
 * @param trusted        whether the client holds {@code TRUSTED_CLOCK}
 * @param priority       whether it holds {@code COMMIT_PRIORITY}
 * @param writes         what it writes
 * @param guards         keys and ranges it does not write but that must not have changed since its snapshot: the
 *                       definitions of the tables it writes, the rows it references, the reverse-index ranges of
 *                       the rows it deletes (slice 2 plan §7.4); validated like writes, as the model's
 *                       {@code guards}
 * @param reads          what it read, as {@link ReadItem}s: recorded for {@code SERIALIZABLE}, not validated yet
 * @param unique         the unique indexes its rows must not collide in, checked at validation
 * @param owner          the priority transaction whose claims it commits under, the model's {@code owner}; 0 for none.
 *                       While that transaction holds a claim, the commit has no deadline
 */
public record CommitRequest(long txnId, byte[] idempotencyKey, Timestamp snapshot, Timestamp stamp, boolean trusted,
                            boolean priority, List<CommitRecord.Write> writes, List<ReadItem> guards,
                            List<ReadItem> reads, List<UniqueCheck> unique, long owner)
        implements Sequencer.Work {

    /** A commit under no claims. */
    public CommitRequest(long txnId, byte[] idempotencyKey, Timestamp snapshot, Timestamp stamp, boolean trusted,
                         boolean priority, List<CommitRecord.Write> writes, List<ReadItem> guards,
                         List<ReadItem> reads, List<UniqueCheck> unique) {
        this(txnId, idempotencyKey, snapshot, stamp, trusted, priority, writes, guards, reads, unique, 0);
    }

    public CommitRequest {
        idempotencyKey = idempotencyKey == null ? null : idempotencyKey.clone();
        writes = List.copyOf(writes);
        guards = List.copyOf(guards);
        reads = List.copyOf(reads);
        unique = List.copyOf(unique);
    }

    /** A key of a table or index. */
    public record ObjectKey(int objectId, byte[] key) {

        public ObjectKey {
            key = key.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof ObjectKey k && objectId == k.objectId && Arrays.equals(key, k.key);
        }

        @Override
        public int hashCode() {
            return 31 * objectId + Arrays.hashCode(key);
        }
    }

    /** What a read covered: one key, or every key of an object in {@code [from, to)}. */
    public sealed interface ReadItem {

        /** Whether the read covers {@code key} of object {@code object}. */
        boolean covers(int object, byte[] key);
    }

    /** A read of one key. */
    public record KeyRead(int objectId, byte[] key) implements ReadItem {

        @Override
        public boolean covers(int object, byte[] key) {
            return object == objectId && Arrays.equals(key, this.key);
        }
    }

    /** A scan of {@code [from, to)}; {@code to == null} for the end of the object. */
    public record RangeRead(int objectId, byte[] from, byte[] to) implements ReadItem {

        @Override
        public boolean covers(int object, byte[] key) {
            return object == objectId && Arrays.compareUnsigned(key, from) >= 0
                    && (to == null || Arrays.compareUnsigned(key, to) < 0);
        }
    }
}
