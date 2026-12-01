package dev.vexelray.knowledge.testkit.kb;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** A document cites another: an edge, which has vectors of its own in the metadata space. */
@Edge
public record Cites(@Id Ref<Cites> id, @Source @OnDelete(DeleteRule.CASCADE) Ref<Doc> from,
                    @Target @OnDelete(DeleteRule.CASCADE) Ref<Doc> to, String title) {
}
