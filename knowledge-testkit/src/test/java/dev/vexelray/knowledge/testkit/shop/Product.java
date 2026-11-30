package dev.vexelray.knowledge.testkit.shop;

import dev.vexelray.knowledge.api.entity.Entity;
import dev.vexelray.knowledge.api.entity.Id;
import dev.vexelray.knowledge.api.entity.Index;
import dev.vexelray.knowledge.api.entity.Ref;

/** Its price is an embedded record, stored as price_amount and price_currency. */
@Entity
@Index(name = "product_sku", on = "sku", unique = true)
public record Product(@Id Ref<Product> id, String sku, Money price) {
}
