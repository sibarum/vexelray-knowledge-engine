package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Incompatible after MemberRefAdded: the reference's delete rule changed. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
public record MemberRuleChanged(@Id Ref<MemberRuleChanged> id, String name, int age,
                                @OnDelete(DeleteRule.SET_NULL) @Nullable Ref<Club> club) {
}
