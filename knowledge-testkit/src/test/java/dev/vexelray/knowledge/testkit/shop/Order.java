package dev.vexelray.knowledge.testkit.shop;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.Decimal;
import dev.vexelray.knowledge.api.entity.Entity;
import dev.vexelray.knowledge.api.entity.Id;
import dev.vexelray.knowledge.api.entity.OnDelete;
import dev.vexelray.knowledge.api.entity.Ref;

import java.math.BigDecimal;
import java.util.List;

/** Deleted with its customer. */
@Entity
public record Order(@Id Ref<Order> id, @OnDelete(DeleteRule.CASCADE) Ref<Customer> customer,
                    @Decimal(precision = 12, scale = 2) BigDecimal total, List<String> tags) {
}
