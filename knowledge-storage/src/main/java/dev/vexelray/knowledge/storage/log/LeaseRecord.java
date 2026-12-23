package dev.vexelray.knowledge.storage.log;

import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;

/**
 * A leader's lease as the log holds it (slice 7 plan N-4, §6.3): the leader serves no read above {@code until} before
 * a later lease of its is committed. A leader of a later term commits nothing until its clock is past it.
 *
 * <pre>
 * until    {@link Timestamp#BYTES} bytes
 * leader   varint: the replica's number
 * </pre>
 *
 * @param until  the lease's end
 * @param leader the replica that leads
 */
public record LeaseRecord(Timestamp until, int leader) {

    public LeaseRecord {
        if (until == null || leader < 1) {
            throw new IllegalArgumentException("a lease until " + until + " of replica " + leader);
        }
    }

    public byte[] encode() {
        ByteWriter out = new ByteWriter();
        out.writeBytes(until.toBytes());
        Varint.write(out, leader);
        return out.toByteArray();
    }

    /**
     * Decodes a lease record's payload.
     *
     * @throws MalformedException if it is not one
     */
    public static LeaseRecord decode(byte[] payload) {
        ByteReader in = new ByteReader(payload);
        try {
            LeaseRecord r = new LeaseRecord(Timestamp.readFrom(in.readBytes(Timestamp.BYTES), 0),
                    Varint.readLength(in, Integer.MAX_VALUE));
            if (in.hasRemaining()) {
                throw new MalformedException(in.remaining() + " bytes after a lease record");
            }
            return r;
        } catch (IllegalArgumentException e) {
            throw new MalformedException(e.getMessage());
        }
    }
}
