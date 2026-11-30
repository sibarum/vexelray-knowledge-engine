package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Incompatible: age removed. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
public record MemberRemoved(@Id Ref<MemberRemoved> id, String name) {
}
