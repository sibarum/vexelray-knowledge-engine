package dev.vexelray.knowledge.api.vector;

/**
 * Where an embedding version is in its life (architecture.md §5.5, slice 4 plan §4). Stored by name.
 *
 * <ul>
 *   <li>{@link #BUILDING}: being filled by clients in ordinary transactions; not enforced, and not chosen by a query
 *       that names only the base.</li>
 *   <li>{@link #ACTIVE}: enforced at commit if synchronous; reached only when every entity of its types has a current
 *       vector.</li>
 *   <li>{@link #DEFAULT}: active, and the version a query naming only the base ({@code doc}) gets. One per base.</li>
 *   <li>{@link #RETIRED}: no longer enforced, and refused to queries at snapshots after its retirement; dropped once no
 *       snapshot can read it.</li>
 * </ul>
 */
public enum EmbeddingState {
    BUILDING,
    ACTIVE,
    DEFAULT,
    RETIRED
}
