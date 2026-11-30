package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Under an order, deleted with it; refers to a product. */
@Entity
@Check(name = "positive", expr = "(> qty 0)")
public record Line(@Id Ref<Line> id, @Parent @OnDelete(DeleteRule.CASCADE) Ref<Order> order, Ref<Product> product,
                   int qty) {
}
