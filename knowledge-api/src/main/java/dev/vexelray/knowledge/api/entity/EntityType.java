package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;

/**
 * An entity type as {@code knowledge-processor} compiles it (slice 2 plan §7.2): its table and its codec, as
 * straight-line code reading and building the record's components. Nothing at runtime inspects the record. Each
 * generated metamodel class holds one, as {@code Person_.TYPE}.
 *
 * <p>A row here has the generated table's columns in the generated order; the engine maps it to the stored order,
 * which differs once columns have been added.
 *
 * @param <T> the record
 */
public interface EntityType<T> {

    /** The table: columns in component order, indexes, references and checks. */
    TableDef table();

    /** The record class, which {@code Txn.put} finds the type by. */
    Class<T> javaType();

    /** The entity's own ID: its {@link Id @Id} component. */
    Ref<T> id(T entity);

    /** The entity's columns, without its ID. */
    Row toRow(T entity);

    /** The entity with this ID and these columns. */
    T fromRow(dev.vexelray.knowledge.api.Id id, Row row);
}
