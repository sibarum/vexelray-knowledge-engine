package dev.vexelray.knowledge.api.entity;

/**
 * A typed reference to an entity of type {@code T}: its entity ID. Stored as an {@code id} column; as a component of
 * an entity it is a foreign key (slice 2 plan §7.4), and the engine checks on every write that the ID's classifier is
 * {@code T}'s table and that the entity exists. Resolving one is always explicit: {@code Txn.get(ref)} or a query's
 * fetch plan, never a query behind the caller's back.
 *
 * @param id  the entity's ID
 * @param <T> the entity type
 */
public record Ref<T>(dev.vexelray.knowledge.api.Id id) {

    public Ref {
        if (id == null) {
            throw new IllegalArgumentException("a reference to no ID");
        }
    }

    /** The reference with this ID; its classifier is checked when it is written or resolved. */
    public static <T> Ref<T> of(dev.vexelray.knowledge.api.Id id) {
        return new Ref<>(id);
    }

    @Override
    public String toString() {
        return "Ref(" + id + ")";
    }
}
