package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A session logged in (M6 plan A-8): the role it acts as, and SCRAM's {@code server-final-message}, the server's
 * signature, which proves to the client that the server holds the verifier; empty for {@code OWNER}.
 *
 * <p>{@code session} names the session to a client that asked for that (slice 7 plan N-10), and to nobody else: it is
 * given back only to one that logs in as the same role again. {@code resumed} says it is the session the client named,
 * with what was open in it; if not, that session is gone.
 */
@IntrabufMessage(name = "knowledge.wire.Welcome", compat = Compat.FULL)
public record Welcome(@IdempotencyKey long id, @Field(nonNull = true) String role,
                      @Field(nonNull = true) String serverFinal, byte[] session, boolean resumed) {

    public static final Topic<Welcome> TOPIC = Topic.edge(Welcome.class);
}
