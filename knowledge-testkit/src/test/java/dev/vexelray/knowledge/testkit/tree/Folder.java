package dev.vexelray.knowledge.testkit.tree;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Under an account, deleted with it. */
@Entity
public record Folder(@Id Ref<Folder> id, @Parent @OnDelete(DeleteRule.CASCADE) Ref<Account> account, String name) {
}
