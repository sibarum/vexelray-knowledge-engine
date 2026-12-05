package dev.vexelray.knowledge.index;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The secondary index plugins a shard has, by kind (architecture.md §10, slice R plan §6.3): a list given in code,
 * never discovered. On {@code vexelray-runtime} the list is an {@code All<IndexPlugin>}; elsewhere it is
 * {@link #builtIn()}, the B-tree. Immutable.
 */
public final class IndexPlugins {

    /** The kind of every declared index, until an index definition names its own: the B-tree's. */
    public static final String DEFAULT_KIND = "btree";

    private final Map<String, IndexPlugin> byKind;

    private IndexPlugins(Map<String, IndexPlugin> byKind) {
        this.byKind = Map.copyOf(byKind);
    }

    /** The built-in plugins: the B-tree. */
    public static IndexPlugins builtIn() {
        return of(List.of(BTreeIndex.PLUGIN));
    }

    /**
     * Exactly {@code plugins}.
     *
     * @throws IllegalArgumentException if two have one kind
     */
    public static IndexPlugins of(List<? extends IndexPlugin> plugins) {
        return new IndexPlugins(Map.of()).with(plugins);
    }

    /**
     * These plugins and {@code more}.
     *
     * @throws IllegalArgumentException if two have one kind
     */
    public IndexPlugins with(List<? extends IndexPlugin> more) {
        Map<String, IndexPlugin> all = new LinkedHashMap<>(byKind);
        for (IndexPlugin p : more) {
            if (all.putIfAbsent(p.kind(), p) != null) {
                throw new IllegalArgumentException("two index plugins of kind " + p.kind());
            }
        }
        return new IndexPlugins(all);
    }

    /** The plugin of {@code kind}, if there is one. */
    public Optional<IndexPlugin> get(String kind) {
        return Optional.ofNullable(byKind.get(kind));
    }

    /** Their kinds, sorted. */
    public List<String> kinds() {
        return byKind.keySet().stream().sorted().toList();
    }
}
