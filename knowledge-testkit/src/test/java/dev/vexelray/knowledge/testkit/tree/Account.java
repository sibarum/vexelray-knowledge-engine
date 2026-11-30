package dev.vexelray.knowledge.testkit.tree;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** A root: its storage key is its ID. */
@Entity
public record Account(@Id Ref<Account> id, String name) {
}
