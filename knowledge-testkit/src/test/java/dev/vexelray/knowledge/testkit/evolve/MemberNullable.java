package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Incompatible: name became nullable. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
public record MemberNullable(@Id Ref<MemberNullable> id, @Nullable String name, int age) {
}
