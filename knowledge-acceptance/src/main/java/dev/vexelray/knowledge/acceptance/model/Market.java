package dev.vexelray.knowledge.acceptance.model;

import dev.vexelray.knowledge.api.entity.Graph;

/** Customers, the products they bought, whom they referred, and the reps serving them. */
@Graph(nodes = {Customer.class, Product.class, Rep.class},
       edges = {Bought.class, Referred.class},
       references = "Customer.rep",
       aliases = @Graph.Alias(label = "Customer.rep", as = "served_by"))
public interface Market {
}
