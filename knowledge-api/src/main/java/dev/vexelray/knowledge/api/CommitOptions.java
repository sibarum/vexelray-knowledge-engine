package dev.vexelray.knowledge.api;

import java.util.Arrays;

/**
 * How a transaction commits. Synchronous and asynchronous commits differ only in whether the caller waits
 * ({@link Txn#commit} or {@link Txn#commitAsync}); both outcomes arrive after the log force, so an acknowledged commit
 * is always durable.
 *
 * @param idempotencyKey a client-chosen key: a retry with it within the window gets the first outcome, and nothing is
 *                       done twice; or {@code null}
 * @param stamp          a trusted client's proposed commit timestamp, a lower bound only; or {@code null}
 */
public record CommitOptions(byte[] idempotencyKey, Timestamp stamp) {

    public CommitOptions {
        idempotencyKey = idempotencyKey == null ? null : idempotencyKey.clone();
    }

    public static CommitOptions none() {
        return new CommitOptions(null, null);
    }

    public static CommitOptions idempotencyKey(byte[] key) {
        return new CommitOptions(key, null);
    }

    @Override
    public byte[] idempotencyKey() {
        return idempotencyKey == null ? null : idempotencyKey.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof CommitOptions c && Arrays.equals(idempotencyKey, c.idempotencyKey)
                && java.util.Objects.equals(stamp, c.stamp);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(idempotencyKey) + java.util.Objects.hashCode(stamp);
    }
}
