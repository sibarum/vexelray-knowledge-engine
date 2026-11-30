package dev.vexelray.knowledge.testkit.graph;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Not co-located: deleted with its source; its target cannot be deleted while it is there. */
@Edge
public record Knows(@Id Ref<Knows> id, @Source @OnDelete(DeleteRule.CASCADE) Ref<Person> from,
                    @Target Ref<Person> to, int since) {
}
