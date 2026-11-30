package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Under a customer, deleted with it. */
@Entity
@Index(name = "order_seq", on = "seq", unique = true)
public record Order(@Id Ref<Order> id, @Parent @OnDelete(DeleteRule.CASCADE) Ref<Customer> customer, long seq) {
}
