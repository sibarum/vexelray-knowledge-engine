package dev.vexelray.knowledge.testkit.kb;

import dev.vexelray.knowledge.api.entity.*;

/** A document, embedded as metadata with its citations. */
@Entity
public record Doc(@Id Ref<Doc> id, String title, @Nullable String team) {
}
