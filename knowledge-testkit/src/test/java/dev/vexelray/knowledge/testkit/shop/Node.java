package dev.vexelray.knowledge.testkit.shop;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.Entity;
import dev.vexelray.knowledge.api.entity.Id;
import dev.vexelray.knowledge.api.entity.Nullable;
import dev.vexelray.knowledge.api.entity.OnDelete;
import dev.vexelray.knowledge.api.entity.Ref;

/** A reference to its own type: chains and cycles, deleted together. */
@Entity
public record Node(@Id Ref<Node> id, String name, @OnDelete(DeleteRule.CASCADE) @Nullable Ref<Node> next) {
}
