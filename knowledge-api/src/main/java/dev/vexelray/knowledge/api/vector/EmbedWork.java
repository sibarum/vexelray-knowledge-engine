package dev.vexelray.knowledge.api.vector;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;

/**
 * An entity to embed, as {@link dev.vexelray.knowledge.api.Engine#take} hands it out (architecture.md §5.5). Its vector
 * goes back with {@link dev.vexelray.knowledge.api.Write#embed}, carrying the token.
 *
 * @param table   the entity's table
 * @param id      the entity
 * @param sources its source columns' values, in the order the version declares them
 * @param token   stands for those values: a vector sent back with it is refused as
 *                {@link dev.vexelray.knowledge.api.Outcome.Stale} once they have changed. It means nothing else to a client
 */
public record EmbedWork(String table, Id id, Row sources, long token) {
}
