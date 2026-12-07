package dev.vexelray.knowledge.api;

import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.ExtensionType;
import dev.vexelray.knowledge.api.entity.GraphType;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.api.entity.SpaceType;

import java.util.ArrayList;
import java.util.List;

/**
 * What a {@link Schema} registers, as data (slice 5 plan C-13): its tables, graphs and embedding spaces, without the
 * codecs that turn its records into rows. It is what crosses a link: a client keeps the codecs and sends this, and the
 * server registers from it alone.
 *
 * @param tables     the tables of the schema's entity types, then of its extension types
 * @param graphs     its graphs
 * @param embeddings its embedding spaces
 */
public record Definitions(List<TableDef> tables, List<GraphDef> graphs, List<EmbeddingDef> embeddings) {

    public Definitions {
        tables = List.copyOf(tables);
        graphs = List.copyOf(graphs);
        embeddings = List.copyOf(embeddings);
    }

    /** The definitions of {@code schema}'s types, extensions, graphs and spaces, in its order. */
    public static Definitions of(Schema schema) {
        List<TableDef> tables = new ArrayList<>();
        for (EntityType<?> t : schema.types()) {
            tables.add(t.table());
        }
        for (ExtensionType<?, ?> x : schema.extensions()) {
            tables.add(x.table());
        }
        return new Definitions(tables, schema.graphs().stream().map(GraphType::graph).toList(),
                schema.embeddings().stream().map(SpaceType::embedding).toList());
    }
}
