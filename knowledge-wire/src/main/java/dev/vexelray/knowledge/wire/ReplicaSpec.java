package dev.vexelray.knowledge.wire;

import dev.vexelray.knowledge.api.ReplicaInfo;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/** One replica in a {@link ReplicaList}, as {@link ReplicaInfo}. */
@IntrabufMessage(name = "knowledge.wire.ReplicaSpec", compat = Compat.FULL)
public record ReplicaSpec(int number, boolean leads, long term, long records, long behind, long silent,
                          boolean copying) {

    public static ReplicaSpec of(ReplicaInfo r) {
        return new ReplicaSpec(r.number(), r.leads(), r.term(), r.records(), r.behind(), r.silent(), r.copying());
    }

    public ReplicaInfo info() {
        return new ReplicaInfo(number, leads, term, records, behind, silent, copying);
    }
}
