package dev.vexelray.knowledge.vector;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The vector index plugins a shard has, by kind (architecture.md §10): {@link HnswPlugin} always, and any given beside
 * it in code. Immutable.
 */
public final class VectorIndexPlugins {

    private final Map<String, VectorIndexPlugin> byKind;

    private VectorIndexPlugins(Map<String, VectorIndexPlugin> byKind) {
        this.byKind = Map.copyOf(byKind);
    }

    /** The built-in plugins: HNSW. */
    public static VectorIndexPlugins builtIn() {
        return new VectorIndexPlugins(Map.of(HnswPlugin.INSTANCE.kind(), HnswPlugin.INSTANCE));
    }

    /**
     * These plugins and {@code more}.
     *
     * @throws IllegalArgumentException if two have one kind
     */
    public VectorIndexPlugins with(VectorIndexPlugin... more) {
        Map<String, VectorIndexPlugin> all = new LinkedHashMap<>(byKind);
        for (VectorIndexPlugin p : more) {
            if (all.putIfAbsent(p.kind(), p) != null) {
                throw new IllegalArgumentException("two vector index plugins of kind " + p.kind());
            }
        }
        return new VectorIndexPlugins(all);
    }

    /** The plugin of {@code kind}, if there is one. */
    public Optional<VectorIndexPlugin> get(String kind) {
        return Optional.ofNullable(byKind.get(kind));
    }

    /** Their kinds, sorted. */
    public List<String> kinds() {
        return byKind.keySet().stream().sorted().toList();
    }
}
