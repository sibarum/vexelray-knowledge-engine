package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.Deadline;
import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A schema change: {@code Ddl}. Its kind names which, and only that kind's fields are set: {@code createTable}
 * (table), {@code dropTable} (name), {@code addColumn} (name, column, type), {@code addIndex} (name, index),
 * {@code addCheck} (name, check), {@code createGraph} (graph), {@code dropGraph} (name), {@code createEmbedding}
 * (space), {@code dropEmbedding} (name) or {@code setEmbeddingState} (name, state). Answered with {@link Ended}.
 */
@IntrabufMessage(name = "knowledge.wire.Alter", compat = Compat.BACKWARD)
public record Alter(@IdempotencyKey long id, @Deadline long within, String kind, String name, TableSpec table,
                    String column, int type, IndexSpec index, CheckSpec check, GraphSpec graph, SpaceSpec space,
                    String state) {

    public static final Topic<Alter> TOPIC = Topic.edge(Alter.class);
}
