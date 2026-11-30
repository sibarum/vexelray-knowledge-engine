package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** A product: lines hold it back from deletion (RESTRICT). */
@Entity
@Index(name = "product_sku", on = "sku", unique = true)
public record Product(@Id Ref<Product> id, String sku, @Decimal(precision = 10, scale = 2) java.math.BigDecimal price) {
}
