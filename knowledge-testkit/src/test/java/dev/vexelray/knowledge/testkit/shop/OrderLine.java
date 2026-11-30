package dev.vexelray.knowledge.testkit.shop;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.Entity;
import dev.vexelray.knowledge.api.entity.Id;
import dev.vexelray.knowledge.api.entity.OnDelete;
import dev.vexelray.knowledge.api.entity.Ref;

/** Deleted with its order; holds its product back from deletion (RESTRICT, the default). */
@Entity
public record OrderLine(@Id Ref<OrderLine> id, @OnDelete(DeleteRule.CASCADE) Ref<Order> order, Ref<Product> product,
                        int quantity) {
}
