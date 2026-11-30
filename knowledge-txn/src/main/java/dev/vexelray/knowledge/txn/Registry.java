package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.entity.EntityType;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The entity types registered with the shard (slice 2 plan §7.3), by record class and by table, and the map between
 * each type's generated column order and its table's stored order. Registration lasts until the shard closes; the
 * catalog is what persists.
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

    private final Map<Class<?>, EntityType<?>> byClass = new ConcurrentHashMap<>();
    private final Map<String, EntityType<?>> byTable = new ConcurrentHashMap<>();
    private final Map<List<Object>, Mapping> mappings = new ConcurrentHashMap<>();

    /** Registers {@code types}, replacing any earlier type of the same class or table. */
    void add(List<EntityType<?>> types) {
        for (EntityType<?> t : types) {
            byClass.put(t.javaType(), t);
            byTable.put(t.table().name(), t);
        }
    }

    /** @throws EngineException if {@code type} is not the type registered for its class */
    void require(EntityType<?> type) {
        if (byClass.get(type.javaType()) != type) {
            throw new EngineException(type.javaType().getSimpleName() + " is not registered; Engine.register its schema");
        }
    }

    /** The type registered for the entity's class. */
    @SuppressWarnings("unchecked")
    <T> EntityType<T> typeOf(T entity) {
        EntityType<?> t = byClass.get(entity.getClass());
        if (t == null) {
            throw new EngineException(entity.getClass().getSimpleName()
                    + " is not a registered entity type; Engine.register its schema");
        }
        return (EntityType<T>) t;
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
     * The map between {@code type}'s rows and {@code table}'s.
     *
     * @throws EngineException if they do not have the same columns, as after the table changed under the type
     */
    Mapping mapping(Catalog.Table table, EntityType<?> type) {
        return mappings.computeIfAbsent(List.of(table, type), k -> {
            TableDef stored = table.def();
            TableDef generated = type.table();
            if (stored.columns().size() != generated.columns().size()) {
                throw new EngineException(type.javaType().getSimpleName() + " has " + generated.columns().size()
                        + " columns, table " + stored.name() + " " + stored.columns().size() + "; register it again");
            }
            int[] map = new int[stored.columns().size()];
            for (int i = 0; i < map.length; i++) {
                ColumnDef c = stored.columns().get(i);
                if (!generated.hasColumn(c.name())) {
                    throw new EngineException(type.javaType().getSimpleName() + " has no column " + c.name()
                            + ", which table " + stored.name() + " has; register it again");
                }
                map[i] = generated.columnIndex(c.name());
            }
            return new Mapping(map);
        });
    }
}
