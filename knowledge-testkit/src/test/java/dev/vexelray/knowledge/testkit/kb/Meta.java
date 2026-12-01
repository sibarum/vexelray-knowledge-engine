package dev.vexelray.knowledge.testkit.kb;

import dev.vexelray.knowledge.api.entity.Embedding;
import dev.vexelray.knowledge.api.vector.ElementType;

/** Titles of documents and of citations, an edge type: one space over two types, asynchronous in spirit. */
@Embedding(key = "meta@v1", of = {Doc.class, Cites.class}, from = "title", type = ElementType.FLOAT16, dims = 3,
           synchronous = false)
public interface Meta {
}
