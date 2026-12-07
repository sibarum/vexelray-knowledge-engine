package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * Registers definitions as data: {@code Engine.register(Definitions)} (C-13). Answered with {@link Ended}.
 */
@IntrabufMessage(name = "knowledge.wire.Register", compat = Compat.BACKWARD)
public record Register(@IdempotencyKey long id, @Deadline long within, @Field(nonNull = true) List<TableSpec> tables,
                       @Field(nonNull = true) List<GraphSpec> graphs, @Field(nonNull = true) List<SpaceSpec> spaces) {

    public static final Topic<Register> TOPIC = Topic.edge(Register.class);
}
