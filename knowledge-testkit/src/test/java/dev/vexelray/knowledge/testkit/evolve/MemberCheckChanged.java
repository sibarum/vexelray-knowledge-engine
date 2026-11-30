package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Incompatible after MemberCheckAdded: the check's expression changed. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
@Check(name = "grown", expr = "(>= age 21)")
public record MemberCheckChanged(@Id Ref<MemberCheckChanged> id, String name, int age) {
}
