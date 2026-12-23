package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/** A record of the log in a {@link PeerAppend}: its term, its type and its bytes. Its index is its place there. */
@IntrabufMessage(name = "knowledge.wire.PeerEntry", compat = Compat.FULL)
public record PeerEntry(long term, int type, @Field(nonNull = true) byte[] payload) {
}
