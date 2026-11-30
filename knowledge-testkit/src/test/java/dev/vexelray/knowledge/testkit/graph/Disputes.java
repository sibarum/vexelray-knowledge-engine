package dev.vexelray.knowledge.testkit.graph;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** An edge whose target is an edge: deleted with it. */
@Edge
public record Disputes(@Id Ref<Disputes> id, @Source @OnDelete(DeleteRule.CASCADE) Ref<Person> who,
                       @Target @OnDelete(DeleteRule.CASCADE) Ref<Authored> what, @Nullable String why) {
}
