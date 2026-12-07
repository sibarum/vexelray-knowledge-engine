package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.RowCursor;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.EntityType;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.evolve.Club;
import dev.vexelray.knowledge.testkit.evolve.Club_;
import dev.vexelray.knowledge.testkit.evolve.MemberCheckAdded;
import dev.vexelray.knowledge.testkit.evolve.MemberCheckAdded_;
import dev.vexelray.knowledge.testkit.evolve.MemberCheckChanged_;
import dev.vexelray.knowledge.testkit.evolve.MemberIndexAdded_;
import dev.vexelray.knowledge.testkit.evolve.MemberIndexChanged_;
import dev.vexelray.knowledge.testkit.evolve.MemberIndexRemoved_;
import dev.vexelray.knowledge.testkit.evolve.MemberNullable_;
import dev.vexelray.knowledge.testkit.evolve.MemberParented_;
import dev.vexelray.knowledge.testkit.evolve.MemberRefAdded;
import dev.vexelray.knowledge.testkit.evolve.MemberRefAdded_;
import dev.vexelray.knowledge.testkit.evolve.MemberRemoved_;
import dev.vexelray.knowledge.testkit.evolve.MemberRenamed_;
import dev.vexelray.knowledge.testkit.evolve.MemberRetyped_;
import dev.vexelray.knowledge.testkit.evolve.MemberRuleChanged_;
import dev.vexelray.knowledge.testkit.evolve.MemberV1;
import dev.vexelray.knowledge.testkit.evolve.MemberV1_;
import dev.vexelray.knowledge.testkit.evolve.MemberV2;
import dev.vexelray.knowledge.testkit.evolve.MemberV2_;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 2 plan §8.1, registration: each compatible change of §4 is applied, each incompatible one refused with the
 * difference, one test each; rows stored before a change read through the new type.
 */
class RegistrationTest {

    final FaultyFileIO io = new FaultyFileIO();
    final List<ShardEngine> open = new ArrayList<>();
    LocalDriver driver;

    ShardEngine open() throws IOException {
        driver = new LocalDriver();
        ShardEngine e = Hosts.open(io, EngineTest.SETTINGS, driver);
        open.add(e);
        return e;
    }

    @AfterEach
    void close() {
        for (ShardEngine e : open) {
            e.close();
        }
        if (driver != null && driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    static Schema of(EntityType<?>... types) {
        return () -> List.of(types);
    }

    /**
     * Registers {@code schema} with {@code e}: here as an application in process does, with its codecs.
     * {@link RegistrationAsDataTest} registers its definitions instead, as a server does for a client (slice 5 C-13).
     */
    Outcome register(ShardEngine e, Schema schema) {
        return e.register(schema);
    }

    static Outcome commit(ShardEngine e, Consumer<Txn> body) {
        return EntityTest.commit(e, body);
    }

    /** An engine with member as MemberV1 holds it, with three members aged 20, 30 and 40. */
    ShardEngine withMembers() throws IOException {
        ShardEngine e = open();
        assertTrue(register(e, of(MemberV1_.TYPE, Club_.TYPE)).committed());
        assertTrue(commit(e, t -> {
            for (int age = 20; age <= 40; age += 10) {
                t.put(new MemberV1(t.newRef(MemberV1_.TYPE), "m" + age, age));
            }
        }).committed());
        return e;
    }

    void refused(ShardEngine e, EntityType<?> type, String difference) {
        EngineException x = assertThrows(EngineException.class, () -> register(e, of(type)));
        assertTrue(x.getMessage().contains(difference), "expected \"" + difference + "\" in: " + x.getMessage());
    }

    @Test
    void registeringCreatesTablesOnceAndAgainIsHarmless() throws IOException {
        ShardEngine e = withMembers();
        assertEquals(List.of("name", "age"), e.table("member").orElseThrow().columns().stream()
                .map(c -> c.name()).toList());
        assertTrue(register(e, of(MemberV1_.TYPE, Club_.TYPE)).committed());
        assertEquals(MemberV1_.TYPE.table(), e.table("member").orElseThrow());
    }

    @Test
    void aNewNullableComponentIsAddedAndOldRowsReadItAsNull() throws IOException {
        ShardEngine e = withMembers();
        assertTrue(register(e, of(MemberV2_.TYPE)).committed());
        assertEquals(List.of("name", "age", "nick"), e.table("member").orElseThrow().columns().stream()
                .map(c -> c.name()).toList(), "stored where they were, the new column last");
        List<MemberV2> members = new ArrayList<>();
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scanIndex("member_name", KeyRange.all())) {
            while (c.next()) {
                members.add(t.get(Ref.<MemberV2>of(c.id())).orElseThrow());
            }
        }
        assertEquals(3, members.size());
        assertTrue(members.stream().allMatch(m -> m.nick() == null && m.age() >= 20), members.toString());
        MemberV2 renamed = new MemberV2(members.getFirst().id(), "m20", "twenty", 21);
        assertTrue(commit(e, t -> t.put(renamed)).committed());
        assertEquals(renamed, EntityTest.read(e, renamed.id()).orElseThrow());
        // The old type no longer fits the table.
        assertThrows(EngineException.class, () -> commit(e, t -> t.put(new MemberV1(t.newRef(MemberV1_.TYPE), "x", 1))));
    }

    @Test
    void aNewIndexIsBuiltOverTheRowsStored() throws IOException {
        ShardEngine e = withMembers();
        assertTrue(register(e, of(MemberIndexAdded_.TYPE)).committed());
        try (Txn t = e.begin(TxnOptions.snapshot()); RowCursor c = t.scanIndex("member_age", KeyRange.equal(30))) {
            assertTrue(c.next());
            assertEquals("m30", c.row().get(0));
        }
        assertInstanceOf(Outcome.ConstraintViolated.class, commit(e, t -> t.insert("member",
                dev.vexelray.knowledge.api.Row.of("dup", 30))), "enforced from then on");
    }

    @Test
    void aNewUniqueIndexTheRowsBreakIsRefusedAndNothingChanges() throws IOException {
        ShardEngine e = withMembers();
        assertTrue(commit(e, t -> t.put(new MemberV1(t.newRef(MemberV1_.TYPE), "again", 30))).committed());
        Outcome o = register(e, of(MemberIndexAdded_.TYPE));
        assertTrue(assertInstanceOf(Outcome.ConstraintViolated.class, o).constraint().contains("member_age"), o.toString());
        assertEquals(MemberV1_.TYPE.table(), e.table("member").orElseThrow());
    }

    @Test
    void aNewCheckIsCheckedOverTheRowsStored() throws IOException {
        ShardEngine e = withMembers();
        assertTrue(register(e, of(MemberCheckAdded_.TYPE)).committed());
        assertInstanceOf(Outcome.ConstraintViolated.class,
                commit(e, t -> t.put(new MemberCheckAdded(t.newRef(MemberCheckAdded_.TYPE), "kid", 9))));
        refused(e, MemberCheckChanged_.TYPE, "check member.grown: (>= age 18) → (>= age 21)");

        ShardEngine young = open2();
        assertTrue(register(young, of(MemberV1_.TYPE)).committed());
        assertTrue(commit(young, t -> t.put(new MemberV1(t.newRef(MemberV1_.TYPE), "kid", 9))).committed());
        Outcome o = register(young, of(MemberCheckAdded_.TYPE));
        assertTrue(assertInstanceOf(Outcome.ConstraintViolated.class, o).constraint().contains("member.grown"),
                o.toString());
    }

    /** A second engine, in its own files. */
    ShardEngine open2() throws IOException {
        LocalDriver d = new LocalDriver();
        ShardEngine e = Hosts.open(new FaultyFileIO(), EngineTest.SETTINGS, d);
        open.add(e);
        return e;
    }

    @Test
    void aNewReferenceColumnIsAdded() throws IOException {
        ShardEngine e = withMembers();
        assertTrue(register(e, of(MemberRefAdded_.TYPE)).committed());
        Ref<Club>[] club = new Ref[1];
        Ref<MemberRefAdded>[] m = new Ref[1];
        assertTrue(commit(e, t -> {
            club[0] = t.newRef(Club_.TYPE);
            t.put(new Club(club[0], "chess"));
            m[0] = t.newRef(MemberRefAdded_.TYPE);
            t.put(new MemberRefAdded(m[0], "n", 50, club[0]));
        }).committed());
        assertInstanceOf(Outcome.ConstraintViolated.class, commit(e, t -> t.delete(club[0])), "RESTRICT");
        refused(e, MemberRuleChanged_.TYPE,
                "member.club: a reference to club on delete RESTRICT → a reference to club on delete SET_NULL");
    }

    @Test
    void eachIncompatibleChangeIsRefusedWithTheDifference() throws IOException {
        ShardEngine e = withMembers();
        refused(e, MemberRetyped_.TYPE, "member.age: int4 → int8");
        refused(e, MemberRemoved_.TYPE, "member.age: removed");
        refused(e, MemberRenamed_.TYPE, "member.years: added, but not nullable");
        refused(e, MemberRenamed_.TYPE, "member.age: removed");
        refused(e, MemberNullable_.TYPE, "member.name: not null → nullable");
        refused(e, MemberIndexRemoved_.TYPE, "index member_name: removed");
        refused(e, MemberIndexChanged_.TYPE, "index member_name: on [name] → unique on [name]");
        refused(e, MemberParented_.TYPE, "member: parent null → club");
        assertEquals(MemberV1_.TYPE.table(), e.table("member").orElseThrow(), "nothing was applied");
        // Two types of one table in one schema.
        assertThrows(EngineException.class, () -> register(e, of(MemberV1_.TYPE, MemberV2_.TYPE)));
    }
}
