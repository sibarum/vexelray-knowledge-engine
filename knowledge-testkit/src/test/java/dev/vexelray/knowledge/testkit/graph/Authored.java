package dev.vexelray.knowledge.testkit.graph;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Co-located with its author: deleted with either end. */
@Edge
public record Authored(@Id Ref<Authored> id, @Source @Parent @OnDelete(DeleteRule.CASCADE) Ref<Person> author,
                       @Target @OnDelete(DeleteRule.CASCADE) Ref<Report> report, int year) {
}
