package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * The answer to {@link Inspect}: only the field its kind reads is filled; the others are empty. {@code names} holds
 * {@code memberOf}'s roles, or {@code owner}'s one owner if the table has one.
 */
@IntrabufMessage(name = "knowledge.wire.Inspected", compat = Compat.FULL)
public record Inspected(@IdempotencyKey long id, @Field(nonNull = true) List<RoleSpec> roles,
                        @Field(nonNull = true) List<String> names, @Field(nonNull = true) List<GrantSpec> grants,
                        @Field(nonNull = true) List<PolicySpec> policies, boolean on,
                        @Field(nonNull = true) List<TokenSpec> tokens) {

    public static final Topic<Inspected> TOPIC = Topic.edge(Inspected.class);
}
