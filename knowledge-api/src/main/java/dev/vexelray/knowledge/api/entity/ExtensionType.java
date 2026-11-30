package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;

/**
 * An extension type as {@code knowledge-processor} compiles it: its table, an extension of its base's, and its codec.
 * Each generated metamodel holds one, as {@code Flagged_.TYPE}.
 *
 * @param <X> the extension record
 * @param <B> the base entity type
 */
public interface ExtensionType<X extends Extension<B>, B> {

    /** The table, whose {@link TableDef#extensionOf} is the base's. */
    TableDef table();

    /** The record class, which {@code Txn.promote} finds the type by. */
    Class<X> javaType();

    /** The extension's columns. */
    Row toRow(X extension);

    /** The extension with these columns. */
    X fromRow(Row row);
}
