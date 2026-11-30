package dev.vexelray.knowledge.testkit.tree;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Not in the hierarchy: a plain reference into it, deleted with its doc. */
@Entity
public record Comment(@Id Ref<Comment> id, @OnDelete(DeleteRule.CASCADE) Ref<Doc> doc, String text) {
}
