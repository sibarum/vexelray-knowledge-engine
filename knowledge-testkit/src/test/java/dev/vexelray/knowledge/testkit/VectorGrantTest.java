package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Ref;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FaultyFileIO;
import dev.vexelray.knowledge.testkit.kb.Chunk;
import dev.vexelray.knowledge.testkit.kb.Chunk_;
import dev.vexelray.knowledge.testkit.kb.Doc;
import dev.vexelray.knowledge.testkit.kb.DocV1_;
import dev.vexelray.knowledge.testkit.kb.Doc_;
import dev.vexelray.knowledge.testkit.kb.KbSchema;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * M6 plan W2, A-4: vectors take their grants from the entity table they belong to. Embedding or removing a vector
 * needs {@code UPDATE} on it, and reading one, directly, by its space's table, or by a nearest, needs {@code SELECT} on
 * it. A space is seen only by a role that sees each table it applies to.
 */
final class VectorGrantTest {

    static final String CHUNK = Chunk_.TYPE.table().name();
    static final String QV = VectorQueryTest.QV;

    final FaultyFileIO io = new FaultyFileIO();
    LocalDriver driver;
    Engine engine;
    ShardEngine owner;
    Security security;
    int roles;
    Ref<Chunk> chunk;

    @BeforeEach
    void open() throws IOException {
        driver = new LocalDriver();
        engine = Hosts.open(io, EngineTest.SETTINGS, driver);
        owner = Hosts.inProcess(engine);
        security = owner.security();
        assertTrue(owner.register(KbSchema.INSTANCE).committed());
        Object[] c = new Object[1];
        assertTrue(EntityTest.commit(owner, t -> {
            Ref<Doc> d = t.newRef(Doc_.TYPE);
            t.put(new Doc(d, "Rudders", null));
            Ref<Chunk> x = t.newRef(Chunk_.TYPE);
            t.put(new Chunk(x, d, "Ships are steered by rudders.", 0));
            t.embed(DocV1_.SPACE, x, VectorTest.A, null);
            c[0] = x;
        }).committed());
        chunk = GrantTest.cast(c[0]);
    }

    @AfterEach
    void close() {
        engine.close();
        if (driver.failure() != null) {
            throw new AssertionError("a step failed", driver.failure());
        }
    }

    /** An operation, and the actions each of which alone allows it. */
    record Case(String name, List<Action> needs, BiConsumer<VectorGrantTest, Txn> op) {
        Case(String name, Action needs, BiConsumer<VectorGrantTest, Txn> op) {
            this(name, List.of(needs), op);
        }
    }

    static final List<Case> CASES = List.of(
            new Case("embed", List.of(Action.UPDATE, Action.EMBED), (x, t) -> t.embed(DocV1_.SPACE, x.chunk, VectorTest.B, null)),
            new Case("unembed", List.of(Action.UPDATE, Action.EMBED), (x, t) -> t.unembed(CHUNK, x.chunk.id(), DocV1_.SPACE.key())),
            new Case("vector", Action.SELECT, (x, t) -> t.vector(DocV1_.SPACE, x.chunk)),
            new Case("the space's table", Action.SELECT, (x, t) -> t.get("$vec:doc@v1:" + CHUNK, x.chunk.id())),
            new Case("nearest", Action.SELECT, (x, t) -> t.query(IrText.parseRel("(project (nearest (scan " + CHUNK
                    + " c) c doc@v1 cosine " + QV + " 2 -) out (t c.text))"))),
            new Case("similarity", Action.SELECT, (x, t) -> t.query(IrText.parseRel("(project (scan " + CHUNK
                    + " c) out (s (similarity cosine doc@v1 c " + QV + ")))"))));

    EngineException run(Case c, List<Action> grants) {
        String r = "v" + roles++;
        assertTrue(security.change(new SecurityChange.CreateRole(Role.user(r))).committed());
        for (Action a : grants) {
            assertTrue(security.change(new SecurityChange.AddGrant(Grant.on(r, a, CHUNK))).committed());
        }
        try (Txn t = owner.as(r).begin(TxnOptions.snapshot())) {
            c.op().accept(this, t);
            return null;
        } catch (EngineException e) {
            return e;
        }
    }

    @Test
    void vectorsTakeTheGrantsOfTheirEntityTable() {
        List<String> failures = new ArrayList<>();
        for (Case c : CASES) {
            for (Action a : c.needs()) {
                EngineException with = run(c, List.of(a));
                if (with != null) {
                    failures.add(c.name() + ": refused with " + a + ": " + with.getMessage());
                }
            }
            if (run(c, List.of()) == null) {
                failures.add(c.name() + ": allowed with no grants");
            }
            List<Action> others = new ArrayList<>(List.of(Action.values()));
            others.removeAll(c.needs());
            EngineException without = run(c, others);
            if (!(without instanceof AccessDenied)) {
                failures.add(c.name() + ": with every other grant, " + (without == null ? "allowed"
                        : "refused but not denied: " + without.getMessage()));
            }
        }
        assertTrue(failures.isEmpty(), String.join("\n", failures));
    }

    @Test
    void aSpaceIsAbsentToARoleThatDoesNotSeeItsTables() {
        String r = "v" + roles++;
        assertTrue(security.change(new SecurityChange.CreateRole(Role.user(r))).committed());
        ShardEngine as = owner.as(r);
        assertTrue(as.embedding(DocV1_.SPACE.key()).isEmpty());
        try (Txn t = as.begin(TxnOptions.snapshot())) {
            assertTrue(t.embedding("doc").isEmpty());
        }
        assertTrue(security.change(new SecurityChange.AddGrant(Grant.on(r, Action.INSERT, CHUNK))).committed());
        assertTrue(owner.as(r).embedding(DocV1_.SPACE.key()).isPresent());
    }
}
