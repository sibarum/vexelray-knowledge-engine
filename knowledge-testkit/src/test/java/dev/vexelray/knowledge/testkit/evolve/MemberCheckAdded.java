package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Compatible: a new check. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
@Check(name = "grown", expr = "(>= age 18)")
public record MemberCheckAdded(@Id Ref<MemberCheckAdded> id, String name, int age) {
}
