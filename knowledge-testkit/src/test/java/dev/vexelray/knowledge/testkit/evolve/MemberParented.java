package dev.vexelray.knowledge.testkit.evolve;

import dev.vexelray.knowledge.api.entity.*;

/** Incompatible: member gains a parent, which would change every storage key. */
@Entity(table = "member")
@Index(name = "member_name", on = "name")
public record MemberParented(@Id Ref<MemberParented> id, @Parent Ref<Club> club, String name, int age) {
}
