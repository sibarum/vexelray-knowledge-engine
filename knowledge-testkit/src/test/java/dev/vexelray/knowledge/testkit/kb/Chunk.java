package dev.vexelray.knowledge.testkit.kb;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** A passage of a document, under it: what the document spaces embed. */
@Entity
public record Chunk(@Id Ref<Chunk> id, @Parent @OnDelete(DeleteRule.CASCADE) Ref<Doc> doc, String text, int seq) {
}
