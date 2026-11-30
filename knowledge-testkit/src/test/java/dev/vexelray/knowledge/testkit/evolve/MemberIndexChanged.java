package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Incompatible: the index became unique. */
@Entity(table = "member")
@Index(name = "member_name", on = "name", unique = true)
public record MemberIndexChanged(@Id Ref<MemberIndexChanged> id, String name, int age) {
}
