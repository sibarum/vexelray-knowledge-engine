package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Compatible: a new nullable component, in the middle. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
public record MemberV2(@Id Ref<MemberV2> id, String name, @Nullable String nick, int age) {
}
