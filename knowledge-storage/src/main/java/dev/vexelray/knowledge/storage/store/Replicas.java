package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * The replicas a store is one of, as the offline tool formed them (slice 7 plan N-7). Fixed while they run. A store
 * never formed has none and is a cluster of one.
 *
 * @param forming the forming's identity: replicas of different formings refuse each other
 * @param members every replica's number, rising
 * @param self    this one's; 0 in a store formed and not yet given its number, which is not to be opened. So a copy of
 *                its directory cannot run as the replica it was copied from
 */
public record Replicas(UUID forming, List<Integer> members, int self) {

    public Replicas {
        members = List.copyOf(members);
        for (int i = 0; i < members.size(); i++) {
            if (members.get(i) < 1 || i > 0 && members.get(i) <= members.get(i - 1)) {
                throw new IllegalArgumentException("replicas " + members);
            }
        }
        if (forming == null || self != 0 && !members.contains(self)) {
            throw new IllegalArgumentException("replica " + self + " of " + members + ", formed as " + forming);
        }
    }

    void encode(ByteWriter out) {
        out.writeLong(forming.getMostSignificantBits());
        out.writeLong(forming.getLeastSignificantBits());
        Varint.write(out, members.size());
        members.forEach(m -> Varint.write(out, m));
        Varint.write(out, self);
    }

    static Replicas decode(ByteReader in) {
        UUID forming = new UUID(in.readLong(), in.readLong());
        int n = Varint.readLength(in, in.remaining());
        List<Integer> members = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            members.add(Varint.readLength(in, Integer.MAX_VALUE));
        }
        int self = Varint.readLength(in, Integer.MAX_VALUE);
        try {
            return new Replicas(forming, members, self);
        } catch (IllegalArgumentException e) {
            throw new MalformedException(e.getMessage());
        }
    }
}
