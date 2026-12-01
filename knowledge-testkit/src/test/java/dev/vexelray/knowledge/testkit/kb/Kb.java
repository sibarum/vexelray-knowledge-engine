package dev.vexelray.knowledge.testkit.kb;

import dev.vexelray.knowledge.api.entity.Graph;

/** Documents citing documents, and the chunks of each: what a search steered by meaning traverses. */
@Graph(nodes = {Doc.class, Chunk.class},
       edges = Cites.class,
       references = "Chunk.doc",
       aliases = @Graph.Alias(label = "Chunk.doc", as = "of"))
public interface Kb {
}
