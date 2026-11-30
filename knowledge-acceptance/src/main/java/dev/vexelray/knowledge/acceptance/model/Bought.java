package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** A customer bought a product: co-located under the customer, deleted with either end. */
@Edge
public record Bought(@Id Ref<Bought> id, @Source @Parent @OnDelete(DeleteRule.CASCADE) Ref<Customer> customer,
                     @Target @OnDelete(DeleteRule.CASCADE) Ref<Product> product, int times) {
}
