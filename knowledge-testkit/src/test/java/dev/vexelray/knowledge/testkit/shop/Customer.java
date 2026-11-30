package dev.vexelray.knowledge.testkit.shop;

import dev.vexelray.knowledge.api.entity.Entity;
import dev.vexelray.knowledge.api.entity.Id;
import dev.vexelray.knowledge.api.entity.Ref;

@Entity
public record Customer(@Id Ref<Customer> id, String name) {
}
