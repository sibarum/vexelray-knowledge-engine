package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** The first version of table member; every other Member* is a change to it, compatible or not. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
public record MemberV1(@Id Ref<MemberV1> id, String name, int age) {
}
