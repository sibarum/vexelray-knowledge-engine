package dev.vexelray.knowledge.index;

import java.util.Arrays;

/**
 * What a commit must check for a unique index: once it is applied, the only live entry beginning with {@code prefix}
 * (the indexed values) is {@code own} (this row's entry). The sequencer checks it against the latest state, the
 * batches in flight and the commits accepted before it in its batch, when it validates (slice 1 plan §7.5 step 3).
 *
 * @param objectId    the index
 * @param prefix      the encoded indexed values
 * @param own         the committing row's entry key
 * @param description the index and values, for the refusal
 */
public record UniqueCheck(int objectId, byte[] prefix, byte[] own, String description) {

    public UniqueCheck {
        prefix = prefix.clone();
        own = own.clone();
    }

    @Override
    public byte[] prefix() {
        return prefix.clone();
    }

    @Override
    public byte[] own() {
        return own.clone();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof UniqueCheck u && objectId == u.objectId && Arrays.equals(prefix, u.prefix)
                && Arrays.equals(own, u.own);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * objectId + Arrays.hashCode(prefix)) + Arrays.hashCode(own);
    }
}
