package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** A customer referred another: not co-located, deleted with either end. */
@Edge
public record Referred(@Id Ref<Referred> id, @Source @OnDelete(DeleteRule.CASCADE) Ref<Customer> by,
                       @Target @OnDelete(DeleteRule.CASCADE) Ref<Customer> who) {
}
