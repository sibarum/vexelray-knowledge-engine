package dev.vexelray.knowledge.testkit.graph;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** A node, citing another: a reference that is an edge of the graph. */
@Entity
public record Report(@Id Ref<Report> id, String title,
                     @OnDelete(DeleteRule.SET_NULL) @Nullable Ref<Report> cites) {
}
