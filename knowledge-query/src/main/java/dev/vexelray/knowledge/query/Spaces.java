package dev.vexelray.knowledge.query;

import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.txn.Catalog;

/**
 * How a query names an embedding space (slice 4 plan §7.7), resolved against the catalog at its snapshot: a key names
 * that version; a base name its default version. A retired version is refused. The planner and the executor resolve
 * with the same schema, so they agree.
 */
public final class Spaces {

    private Spaces() {
    }

    /**
     * The space {@code name} names at {@code schema}'s snapshot.
     *
     * @throws EngineException if there is none, the base has no default, or it is retired
     */
    public static EmbeddingDef resolve(Catalog.Schema schema, String name) {
        EmbeddingDef space;
        if (name.indexOf('@') >= 0) {
            space = schema.embedding(name).orElseThrow(() -> new EngineException("no embedding " + name));
        } else {
            space = schema.embeddings().values().stream()
                    .filter(e -> e.base().equals(name) && e.state() == EmbeddingState.DEFAULT).findFirst()
                    .orElseThrow(() -> new EngineException("embedding " + name + " has no default version"));
        }
        if (space.state() == EmbeddingState.RETIRED) {
            throw new EngineException("embedding " + space.key() + " is retired");
        }
        return space;
    }

    /**
     * The space {@code name} names, checked for a search of {@code table}'s entities with {@code query}.
     *
     * @throws EngineException if it does not resolve, does not apply to the table, or the vector does not fit it
     */
    public static EmbeddingDef resolve(Catalog.Schema schema, String name, String table, Vec query) {
        EmbeddingDef space = resolve(schema, name);
        if (!space.tables().contains(table)) {
            throw new EngineException("embedding " + space.key() + " does not apply to " + table + ", but to "
                    + space.tables());
        }
        if (query.type() != space.type() || query.dims() != space.dims()) {
            throw new EngineException("embedding " + space.key() + " holds " + space.type() + "[" + space.dims()
                    + "] vectors; the query vector is " + query.type() + "[" + query.dims() + "]");
        }
        return space;
    }
}
