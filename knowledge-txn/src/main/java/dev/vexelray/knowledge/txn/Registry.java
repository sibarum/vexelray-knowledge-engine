package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.ExtensionType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The entity and extension types registered with the shard (slice 2 plan §7.3), by record class and by table, and the
 * map between each type's generated column order and its table's stored order. Registration lasts until the shard
 * closes; the catalog is what persists.
 */
final class Registry {

    /**
     * Where each stored column is in a generated row. The two orders differ once a column has been added: stored
     * rows keep their columns where they were, and new ones go at the end.
     */
    record Mapping(int[] generatedOfStored) {

        Row toStored(Row generated) {
            List<Object> out = new ArrayList<>(generatedOfStored.length);
            for (int g : generatedOfStored) {
                out.add(generated.get(g));
            }
            return Row.of(out);
        }

        Row fromStored(Row stored) {
            Object[] out = new Object[generatedOfStored.length];
            for (int i = 0; i < generatedOfStored.length; i++) {
                out[generatedOfStored[i]] = stored.get(i);
            }
            return Row.of(out);
        }
    }

    private final Map<Class<?>, Object> byClass = new ConcurrentHashMap<>();
    private final Map<String, EntityType<?>> byTable = new ConcurrentHashMap<>();
    private final Map<List<Object>, Mapping> mappings = new ConcurrentHashMap<>();

    /** Registers the types, replacing any earlier type of the same class or table. */
    void add(List<EntityType<?>> types, List<ExtensionType<?, ?>> extensions) {
        for (EntityType<?> t : types) {
            byClass.put(t.javaType(), t);
            byTable.put(t.table().name(), t);
        }
        for (ExtensionType<?, ?> x : extensions) {
            byClass.put(x.javaType(), x);
        }
    }

    /** @throws EngineException if {@code type} is not the type registered for its class */
    void require(Class<?> javaType, Object type) {
        if (byClass.get(javaType) != type) {
            throw new EngineException(javaType.getSimpleName() + " is not registered; Engine.register its schema");
        }
    }

    /** The entity type registered for the entity's class. */
    @SuppressWarnings("unchecked")
    <T> EntityType<T> typeOf(T entity) {
        if (!(byClass.get(entity.getClass()) instanceof EntityType<?> t)) {
            throw new EngineException(entity.getClass().getSimpleName()
                    + " is not a registered entity type; Engine.register its schema");
        }
        return (EntityType<T>) t;
    }

    /** The extension type registered for the extension's class. */
    @SuppressWarnings("unchecked")
    <X> ExtensionType<?, ?> extensionTypeOf(X extension) {
        if (!(byClass.get(extension.getClass()) instanceof ExtensionType<?, ?> t)) {
            throw new EngineException(extension.getClass().getSimpleName()
                    + " is not a registered extension type; Engine.register its schema");
        }
        return t;
    }

    /** The type registered for a table. */
    @SuppressWarnings("unchecked")
    <T> EntityType<T> typeOf(Catalog.Table table) {
        EntityType<?> t = byTable.get(table.def().name());
        if (t == null) {
            throw new EngineException("no entity type is registered for table " + table.def().name());
        }
        return (EntityType<T>) t;
    }

    /**
     * The map between the rows of a type whose generated table is {@code generated}, named {@code type}, and
     * {@code table}'s.
     *
     * @throws EngineException if they do not have the same columns, as after the table changed under the type
     */
    Mapping mapping(Catalog.Table table, TableDef generated, String type) {
        return mappings.computeIfAbsent(List.of(table, generated), k -> {
            TableDef stored = table.def();
            if (stored.columns().size() != generated.columns().size()) {
                throw new EngineException(type + " has " + generated.columns().size() + " columns, table "
                        + stored.name() + " " + stored.columns().size() + "; register it again");
            }
            int[] map = new int[stored.columns().size()];
            for (int i = 0; i < map.length; i++) {
                ColumnDef c = stored.columns().get(i);
                if (!generated.hasColumn(c.name())) {
                    throw new EngineException(type + " has no column " + c.name() + ", which table " + stored.name()
                            + " has; register it again");
                }
                map[i] = generated.columnIndex(c.name());
            }
            return new Mapping(map);
        });
    }

    Mapping mapping(Catalog.Table table, EntityType<?> type) {
        return mapping(table, type.table(), type.javaType().getSimpleName());
    }
}
