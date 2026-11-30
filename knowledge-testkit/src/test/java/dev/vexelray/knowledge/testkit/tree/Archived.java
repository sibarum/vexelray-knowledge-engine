package dev.vexelray.knowledge.testkit.tree;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** An extension of a root entity, with a check. */
@Check(name = "has_reason", expr = "(not (= reason \"\"))")
public record Archived(String reason) implements Extension<Account> {
}
