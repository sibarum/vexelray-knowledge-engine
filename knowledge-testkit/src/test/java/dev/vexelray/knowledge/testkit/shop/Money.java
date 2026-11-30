package dev.vexelray.knowledge.testkit.shop;

import java.math.BigDecimal;

/** Not an entity: embedded wherever it is a component. */
public record Money(BigDecimal amount, Currency currency) {
}
