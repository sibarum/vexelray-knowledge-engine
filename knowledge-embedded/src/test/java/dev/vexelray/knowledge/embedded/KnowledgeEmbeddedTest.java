package dev.vexelray.knowledge.embedded;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.security.AccessDenied;
import dev.vexelray.knowledge.api.security.Action;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.security.Grant;
import dev.vexelray.knowledge.api.security.Role;
import dev.vexelray.knowledge.api.security.Security;
import dev.vexelray.knowledge.api.security.SecurityChange;
import dev.vexelray.knowledge.acceptance.Workload;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slice 5 plan §1 item 3: the engine in this JVM, through the server and a client linked to it in-VM. */
final class KnowledgeEmbeddedTest {

    static final TableDef ITEM = TableDef.builder("item").column("name", ColumnType.TEXT).notNull().build();

    @TempDir
    Path dir;

    /** What each part's phases find, as the acceptance binary's test has it. */
    static final Map<String, List<String>> FOUND = Map.of(
            "things", List.of("1000", "1000", "111"),
            "entities", List.of("entities", "entities", "entities"),
            "vectors", List.of("vectors", "vectors", "vectors"));

    /** Every part and phase of the acceptance workload, each phase on an engine started since the last. */
    @Test
    void theAcceptanceWorkloadPasses() {
        for (var part : FOUND.entrySet()) {
            Map<String, String> settings = Map.of("knowledge.dir", dir.resolve(part.getKey()).toString(),
                    "knowledge.store.memtableBytes", "32768", "knowledge.store.blockBytes", "2048");
            for (int phase = 1; phase <= 3; phase++) {
                try (Engine e = KnowledgeEmbedded.start(settings)) {
                    assertEquals(part.getValue().get(phase - 1), Workload.phase(e, part.getKey(), phase));
                }
            }
        }
    }

    static Id insert(Engine e, String name) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            Id id = t.insert("item", Row.of(name));
            assertTrue(t.commit(CommitOptions.none()).committed());
            return id;
        }
    }

    static Optional<Row> read(Engine e, Id id) {
        try (Txn t = e.begin(TxnOptions.snapshot())) {
            return t.get("item", id);
        }
    }

    /**
     * M6, A-12: an embedded engine is the owner, without credentials; started with a role's, it is that role, so an
     * application can try its own grants. A wrong password is refused.
     */
    @Test
    void anEmbeddedEngineIsTheOwnerOrTheRoleItLogsInAs() {
        Id id;
        try (Engine owner = KnowledgeEmbedded.start(dir)) {
            assertTrue(owner.ddl(Ddl.createTable(ITEM)).committed());
            id = insert(owner, "one");
            Security s = owner.security();
            assertTrue(s.change(new SecurityChange.CreateRole(Role.user("reader"))).committed());
            assertTrue(s.change(new SecurityChange.AddGrant(Grant.on("reader", Action.SELECT, "item"))).committed());
            assertTrue(s.setPassword("reader", "pw".toCharArray()).committed());
        }
        try (Engine reader = KnowledgeEmbedded.start(dir, Credentials.password("reader", "pw".toCharArray()))) {
            assertEquals(Optional.of(Row.of("one")), read(reader, id));
            assertThrows(AccessDenied.class, () -> insert(reader, "two"));
        }
        assertThrows(EngineException.class,
                () -> KnowledgeEmbedded.start(dir, Credentials.password("reader", "wrong".toCharArray())).close());
    }

    /** Closing closes every runtime: none of their threads is left, so the JVM could end. */
    @Test
    void closingLeavesNoThreadBehind() throws Exception {
        Set<Thread> before = live();
        try (Engine e = KnowledgeEmbedded.start(dir)) {
            assertTrue(e.ddl(Ddl.createTable(ITEM)).committed());
            insert(e, "one");
        }
        long deadline = System.nanoTime() + 10_000_000_000L;
        Set<Thread> left;
        while (!(left = live().stream().filter(t -> !before.contains(t)).collect(Collectors.toSet())).isEmpty()) {
            assertTrue(System.nanoTime() < deadline, "still running: " + left);
            Thread.sleep(10);
        }
    }

    /** The threads that keep a JVM running. */
    static Set<Thread> live() {
        return Thread.getAllStackTraces().keySet().stream().filter(t -> !t.isDaemon()).collect(Collectors.toSet());
    }

    @Test
    void twoEnginesInOneJvmAreApart() {
        try (Engine a = KnowledgeEmbedded.start(dir.resolve("a"));
             Engine b = KnowledgeEmbedded.start(dir.resolve("b"))) {
            assertTrue(a.ddl(Ddl.createTable(ITEM)).committed());
            Id id = insert(a, "a's");
            assertTrue(b.table("item").isEmpty(), "b has no table of a's");
            assertTrue(b.ddl(Ddl.createTable(ITEM)).committed());
            assertEquals(Optional.of(Row.of("a's")), read(a, id));
            assertEquals(0, count(b));
        }
    }

    static int count(Engine e) {
        int n = 0;
        try (Txn t = e.begin(TxnOptions.snapshot()); var c = t.scan("item")) {
            while (c.next()) {
                n++;
            }
        }
        return n;
    }

    @Test
    void aShardThatCannotOpenFailsTheStart() throws Exception {
        Path file = Files.writeString(dir.resolve("file"), "not a directory");
        assertThrows(EngineException.class, () -> KnowledgeEmbedded.start(file));
        assertThrows(IllegalArgumentException.class,
                () -> KnowledgeEmbedded.start(Map.of("spawn.shard.in", "child")));
    }
}
