package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Compatible: a new nullable reference column. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
public record MemberRefAdded(@Id Ref<MemberRefAdded> id, String name, int age, @Nullable Ref<Club> club) {
}
