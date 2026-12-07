package dev.vexelray.knowledge.wire;

import java.util.List;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A table: {@code TableDef}. Its parent, base and edge ends are null where it has none.
 */
@IntrabufMessage(name = "knowledge.wire.TableSpec", compat = Compat.FULL)
public record TableSpec(String name, @Field(nonNull = true) List<ColumnSpec> columns,
                        @Field(nonNull = true) List<IndexSpec> indexes, @Field(nonNull = true) List<RefSpec> references,
                        @Field(nonNull = true) List<CheckSpec> checks, String parent, String extensionOf,
                        String edgeSource, String edgeTarget) {
}
