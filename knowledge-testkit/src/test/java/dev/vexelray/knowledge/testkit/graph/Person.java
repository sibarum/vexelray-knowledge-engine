package dev.vexelray.knowledge.testkit.graph;

import dev.vexelray.knowledge.api.entity.*;

/** A node. */
@Entity
public record Person(@Id Ref<Person> id, String name) {
}
