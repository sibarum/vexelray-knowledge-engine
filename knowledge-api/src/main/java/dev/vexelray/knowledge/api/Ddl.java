package dev.vexelray.knowledge.api;

import dev.vexelray.knowledge.api.vector.EmbeddingState;

/**
 * A schema change (slice 1 plan §2): create a table with its indexes, drop one, add a nullable column; and (slice 2
 * plan §7.7) add an index or a check to a table that may already hold rows, built online; and (slice 3 plan §7.3)
 * create or drop a graph, which holds no data; and (slice 4 plan §7.2) create or drop an embedding space.
 */
public sealed interface Ddl {

    static Ddl createTable(TableDef table) {
        return new CreateTable(table);
    }

    static Ddl dropTable(String table) {
        return new DropTable(table);
    }

    static Ddl addColumn(String table, String column, ColumnType type) {
        return new AddColumn(table, column, type);
    }

    static Ddl addIndex(String table, IndexDef index) {
        return new AddIndex(table, index);
    }

    static Ddl addCheck(String table, CheckDef check) {
        return new AddCheck(table, check);
    }

    static Ddl createGraph(GraphDef graph) {
        return new CreateGraph(graph);
    }

    static Ddl dropGraph(String graph) {
        return new DropGraph(graph);
    }

    static Ddl createEmbedding(EmbeddingDef embedding) {
        return new CreateEmbedding(embedding);
    }

    static Ddl dropEmbedding(String key) {
        return new DropEmbedding(key);
    }

    static Ddl setEmbeddingState(String key, EmbeddingState state) {
        return new SetEmbeddingState(key, state);
    }

    record CreateTable(TableDef table) implements Ddl {
    }

    record DropTable(String table) implements Ddl {
    }

    /** Adds a nullable column at the end. Rows stored before read it as {@code null}. */
    record AddColumn(String table, String column, ColumnType type) implements Ddl {
    }

    /**
     * Adds an index, built online: maintained by every commit from the change on, filled for the rows already there,
     * then used. A unique index the rows break is dropped again, and the change ends {@code ConstraintViolated}.
     */
    record AddIndex(String table, IndexDef index) implements Ddl {
    }

    /** Adds a check, enforced from the change on and then checked over the rows already there. */
    record AddCheck(String table, CheckDef check) implements Ddl {
    }

    /** Creates a graph over tables that exist; a table it names cannot be dropped while it does. */
    record CreateGraph(GraphDef graph) implements Ddl {
    }

    /** Drops a graph; no rows change. */
    record DropGraph(String graph) implements Ddl {
    }

    /**
     * Creates an embedding space over entity tables that exist, with a vector table for each; a table it applies to
     * cannot be dropped while it does.
     */
    record CreateEmbedding(EmbeddingDef embedding) implements Ddl {
    }

    /** Drops an embedding space, with its vectors. */
    record DropEmbedding(String key) implements Ddl {
    }

    /**
     * Moves an embedding space along its life cycle (slice 4 plan §4, §7.2): from {@code BUILDING} to {@code ACTIVE},
     * {@code DEFAULT} or {@code RETIRED}; between {@code ACTIVE} and {@code DEFAULT}; from either to {@code RETIRED}.
     * Leaving {@code BUILDING} ends {@code ConstraintViolated} unless every entity of its types has a current vector.
     * Becoming {@code DEFAULT} makes the base's previous default {@code ACTIVE} in the same commit.
     */
    record SetEmbeddingState(String key, EmbeddingState state) implements Ddl {
    }
}
