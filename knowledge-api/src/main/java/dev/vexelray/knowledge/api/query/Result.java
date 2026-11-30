package dev.vexelray.knowledge.api.query;

import dev.vexelray.knowledge.api.entity.Ref;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * What a typed query ({@code Txn.query(Query)}) returns: its entities, in order, and the entities its fetch paths
 * reached, which {@link #resolve} gives without another read. Read at the transaction's snapshot, like any read.
 *
 * @param <T> the entity type
 */
public final class Result<T> implements Iterable<T> {

    private final List<T> items;
    private final Map<dev.vexelray.knowledge.api.Id, Object> fetched;
    private final AuditRecord audit;

    public Result(List<T> items, Map<dev.vexelray.knowledge.api.Id, Object> fetched, AuditRecord audit) {
        this.items = List.copyOf(items);
        this.fetched = Map.copyOf(fetched);
        this.audit = audit;
    }

    /** What the query did. */
    public AuditRecord audit() {
        return audit;
    }

    /** The entities, in the query's order. */
    public List<T> list() {
        return items;
    }

    public int size() {
        return items.size();
    }

    @Override
    public Iterator<T> iterator() {
        return items.iterator();
    }

    /**
     * The entity a fetched reference names; {@code null} for a null reference.
     *
     * @throws IllegalStateException if the query did not fetch it: resolving never reads behind the caller's back
     */
    @SuppressWarnings("unchecked")
    public <U> U resolve(Ref<U> ref) {
        if (ref == null) {
            return null;
        }
        Object e = fetched.get(ref.id());
        if (e == null) {
            throw new IllegalStateException(ref + " was not fetched; add its reference to the query's fetch");
        }
        return (U) e;
    }
}
