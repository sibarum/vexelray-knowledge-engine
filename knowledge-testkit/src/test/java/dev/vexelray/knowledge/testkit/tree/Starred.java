package dev.vexelray.knowledge.testkit.tree;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** An extension of a doc in a hierarchy, indexed. */
@Index(name = "starred_by", on = "by")
public record Starred(String by, @Nullable java.time.Instant at) implements Extension<Doc> {
}
