package dev.vexelray.knowledge.testkit.tree;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Under an account, holding it back from deletion (RESTRICT, the default). */
@Entity
public record Note(@Id Ref<Note> id, @Parent Ref<Account> account, String text) {
}
