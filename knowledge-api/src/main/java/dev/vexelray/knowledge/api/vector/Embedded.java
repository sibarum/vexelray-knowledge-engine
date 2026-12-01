package dev.vexelray.knowledge.api.vector;

/**
 * An entity's vector in one embedding space, as a transaction reads it (slice 4 plan §7.3).
 *
 * @param vec         the vector, of the space's element type and dimensions
 * @param instruction the instruction it was computed with, or {@code null}
 * @param stale       whether the entity's sources, or the instruction, are no longer what it was computed from: the
 *                    digest written with it differs from the entity's now
 */
public record Embedded(Vec vec, String instruction, boolean stale) {
}
