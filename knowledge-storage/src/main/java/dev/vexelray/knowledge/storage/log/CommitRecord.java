package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.api.Timestamp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A commit as the log holds it (slice 1 plan §7.3): the transaction, its commit timestamp, its idempotency key and
 * its write set. DDL commits are ordinary writes to the system tables, so this is the only kind of commit.
 *
 * <pre>
 * txn id            varint
 * commit timestamp  12 bytes
 * idempotency key   varint (length + 1, 0 for none), bytes
 * writes            varint count, then each:
 *   object id       varint: the table or index written
 *   key             varint length, bytes
 *   value           varint (length + 1, 0 for a tombstone), bytes
 * </pre>
 *
 * @param txnId          the transaction's id
 * @param commitTs       its commit timestamp
 * @param idempotencyKey the client's key, or {@code null}
 * @param writes         what it wrote, in order
 */
public record CommitRecord(long txnId, Timestamp commitTs, byte[] idempotencyKey, List<Write> writes) {

    /**
     * One write: a version of {@code key} in {@code objectId}.
     *
     * @param objectId the table or index
     * @param key      the encoded key
     * @param value    the encoded row or index value, or {@code null} for a tombstone
     */
    public record Write(int objectId, byte[] key, byte[] value) {

        public Write {
            if (objectId < 0) {
                throw new IllegalArgumentException("object id " + objectId);
            }
            key = key.clone();
            value = value == null ? null : value.clone();
        }

        /** A tombstone: the key deleted. */
        public static Write delete(int objectId, byte[] key) {
            return new Write(objectId, key, null);
        }

        public boolean isTombstone() {
            return value == null;
        }

        @Override
        public byte[] key() {
            return key.clone();
        }

        /** The key's length, without copying it. */
        public int keyLength() {
            return key.length;
        }

        /** The value's length, without copying it; 0 for a tombstone. */
        public int valueLength() {
            return value == null ? 0 : value.length;
        }

        @Override
        public byte[] value() {
            return value == null ? null : value.clone();
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Write w && objectId == w.objectId && Arrays.equals(key, w.key)
                    && Arrays.equals(value, w.value);
        }

        @Override
        public int hashCode() {
            return 31 * (31 * objectId + Arrays.hashCode(key)) + Arrays.hashCode(value);
        }

        @Override
        public String toString() {
            return objectId + ":" + Arrays.toString(key) + "=" + (value == null ? "∅" : Arrays.toString(value));
        }
    }

    public CommitRecord {
        if (txnId < 0) {
            throw new IllegalArgumentException("txn id " + txnId);
        }
        idempotencyKey = idempotencyKey == null ? null : idempotencyKey.clone();
        writes = List.copyOf(writes);
    }

    @Override
    public byte[] idempotencyKey() {
        return idempotencyKey == null ? null : idempotencyKey.clone();
    }

    public byte[] encode() {
        ByteWriter out = new ByteWriter();
        Varint.write(out, txnId);
        out.writeBytes(commitTs.toBytes());
        optional(out, idempotencyKey);
        Varint.write(out, writes.size());
        for (Write w : writes) {
            Varint.write(out, w.objectId);
            Varint.write(out, w.key.length);
            out.writeBytes(w.key);
            optional(out, w.value);
        }
        return out.toByteArray();
    }

    /**
     * Decodes a commit record's payload.
     *
     * @throws MalformedException if it is not one
     */
    public static CommitRecord decode(byte[] payload) {
        ByteReader in = new ByteReader(payload);
        long txnId = Varint.read(in);
        if (txnId < 0) {
            throw new MalformedException("txn id " + Long.toUnsignedString(txnId));
        }
        Timestamp ts;
        try {
            ts = Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0);
        } catch (IllegalArgumentException e) {
            throw new MalformedException(e.getMessage());
        }
        byte[] idem = optional(in);
        int n = Varint.readLength(in, in.remaining());
        List<Write> writes = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int object = Varint.readLength(in, Integer.MAX_VALUE);
            byte[] key = in.readBytes(Varint.readLength(in, in.remaining()));
            writes.add(new Write(object, key, optional(in)));
        }
        if (in.hasRemaining()) {
            throw new MalformedException(in.remaining() + " bytes after a commit record");
        }
        return new CommitRecord(txnId, ts, idem, writes);
    }

    private static void optional(ByteWriter out, byte[] bytes) {
        if (bytes == null) {
            Varint.write(out, 0);
        } else {
            Varint.write(out, bytes.length + 1L);
            out.writeBytes(bytes);
        }
    }

    private static byte[] optional(ByteReader in) {
        int n = Varint.readLength(in, in.remaining() + 1);
        return n == 0 ? null : in.readBytes(n - 1);
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof CommitRecord c && txnId == c.txnId && commitTs.equals(c.commitTs)
                && Arrays.equals(idempotencyKey, c.idempotencyKey) && writes.equals(c.writes);
    }

    @Override
    public int hashCode() {
        return 31 * (31 * (31 * Long.hashCode(txnId) + commitTs.hashCode()) + Arrays.hashCode(idempotencyKey))
                + writes.hashCode();
    }

    @Override
    public String toString() {
        return "commit " + txnId + " @" + commitTs + " " + writes;
    }
}
