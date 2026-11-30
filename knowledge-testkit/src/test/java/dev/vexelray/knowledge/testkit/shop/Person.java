package dev.vexelray.knowledge.testkit.shop;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.Check;
import dev.vexelray.knowledge.api.entity.Entity;
import dev.vexelray.knowledge.api.entity.Id;
import dev.vexelray.knowledge.api.entity.Index;
import dev.vexelray.knowledge.api.entity.Nullable;
import dev.vexelray.knowledge.api.entity.OnDelete;
import dev.vexelray.knowledge.api.entity.Ref;

/** Slice 2 plan §6's person: a unique email, a check, and a reference set to null when its team goes. */
@Entity
@Index(name = "person_email", on = "email", unique = true)
@Check(name = "adult", expr = "(>= age 18)")
public record Person(@Id Ref<Person> id, String name, @Nullable String email, int age,
                     @OnDelete(DeleteRule.SET_NULL) @Nullable Ref<Team> team) {
}
