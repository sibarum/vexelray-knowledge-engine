package dev.vexelray.knowledge.testkit;

import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.Definitions;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.testkit.evolve.Club_;
import dev.vexelray.knowledge.testkit.evolve.MemberV1;
import dev.vexelray.knowledge.testkit.evolve.MemberV1_;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The registration suite again, registering definitions as data (slice 5 plan C-13, W1): what a server runs for a
 * client, which sends its schema's definitions and keeps the codecs. Every check and outcome is the same. Where the
 * definitions commit, the codecs are then registered too, as the client's half, so the suite's entities can be read
 * and written; that registration changes nothing, since the definitions are in.
 */
final class RegistrationAsDataTest extends RegistrationTest {

    @Override
    Outcome register(Engine e, Schema schema) {
        Definitions d = Definitions.of(schema);
        Outcome o = e.register(d);
        if (o.committed()) {
            List<Optional<TableDef>> registered = d.tables().stream().map(t -> e.table(t.name())).toList();
            assertTrue(e.register(schema).committed());
            assertEquals(registered, d.tables().stream().map(t -> e.table(t.name())).toList(),
                    "the codecs changed nothing the definitions registered");
        }
        return o;
    }

    @Test
    void definitionsAloneMakeTablesButNoEntityType() throws IOException {
        Engine e = open();
        assertTrue(e.register(Definitions.of(of(MemberV1_.TYPE, Club_.TYPE))).committed());
        assertEquals(MemberV1_.TYPE.table(), e.table("member").orElseThrow());
        EngineException x = assertThrows(EngineException.class, () -> commit(e, t -> t.put(new MemberV1(
                t.newRef(MemberV1_.TYPE), "ada", 36))));
        assertTrue(x.getMessage().contains("not registered"), x.getMessage());
    }
}
