package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Under a region, deleted with it. */
@Entity
public record Customer(@Id Ref<Customer> id, @Parent @OnDelete(DeleteRule.CASCADE) Ref<Region> region, String name,
                       @OnDelete(DeleteRule.SET_NULL) @Nullable Ref<Rep> rep) {
}
