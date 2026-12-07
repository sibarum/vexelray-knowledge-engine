package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A graph's label: {@code GraphDef.Label}; its column null for an edge table's label.
 */
@IntrabufMessage(name = "knowledge.wire.LabelSpec", compat = Compat.FULL)
public record LabelSpec(String name, String table, String column) {
}
