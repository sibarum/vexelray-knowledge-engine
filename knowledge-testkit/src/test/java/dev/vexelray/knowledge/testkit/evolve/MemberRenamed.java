package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Incompatible: age renamed, which is a removal and an addition. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
public record MemberRenamed(@Id Ref<MemberRenamed> id, String name, int years) {
}
