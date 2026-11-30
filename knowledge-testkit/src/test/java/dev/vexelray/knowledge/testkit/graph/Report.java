package dev.vexelray.knowledge.testkit.graph;

import dev.vexelray.knowledge.api.entity.*;

/** A node. */
@Entity
public record Report(@Id Ref<Report> id, String title) {
}
