package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A read of roles, grants, policies or tokens, as the session's role sees them (M6 plan §6.3, A-20). Its kind is
 * {@code role}, {@code roles}, {@code memberOf}, {@code grants} or {@code tokens} (name, a role), or
 * {@code policies}, {@code rowSecurity} or {@code owner} (name, a table). Answered with {@link Inspected}.
 */
@IntrabufMessage(name = "knowledge.wire.Inspect", compat = Compat.BACKWARD)
public record Inspect(@IdempotencyKey long id, @Deadline long within, String kind, String name) {

    public static final Topic<Inspect> TOPIC = Topic.edge(Inspect.class);
}
