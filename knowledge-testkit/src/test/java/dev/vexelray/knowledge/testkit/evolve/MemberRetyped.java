package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Incompatible: age is int4 in MemberV1. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
public record MemberRetyped(@Id Ref<MemberRetyped> id, String name, long age) {
}
