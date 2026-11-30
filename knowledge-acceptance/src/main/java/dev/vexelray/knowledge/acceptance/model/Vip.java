package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** An extension of a customer. */
public record Vip(String level) implements Extension<Customer> {
}
