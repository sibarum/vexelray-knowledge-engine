package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.entity.*;

/** Incompatible: the index is gone. */
@Entity(table = "member")
public record MemberIndexRemoved(@Id Ref<MemberIndexRemoved> id, String name, int age) {
}
