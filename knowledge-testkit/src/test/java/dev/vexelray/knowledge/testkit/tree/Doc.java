package dev.vexelray.knowledge.testkit.tree;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Under a folder, so under an account too; a link to another doc, cleared when that doc goes. */
@Entity
@Index(name = "doc_title", on = "title")
public record Doc(@Id Ref<Doc> id, @Parent @OnDelete(DeleteRule.CASCADE) Ref<Folder> folder, String title,
                  @OnDelete(DeleteRule.SET_NULL) @Nullable Ref<Doc> link) {
}
