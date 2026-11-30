package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Compatible: a new unique index. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
@Index(name = "member_age", on = "age", unique = true)
public record MemberIndexAdded(@Id Ref<MemberIndexAdded> id, String name, int age) {
}
