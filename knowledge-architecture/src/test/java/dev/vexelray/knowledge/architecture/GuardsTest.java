package dev.vexelray.knowledge.architecture;

import dev.vexelray.knowledge.acceptance.Workload;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.auth.Scram;
import dev.vexelray.knowledge.client.ClientEngine;
import dev.vexelray.knowledge.client.ClientLink;
import dev.vexelray.knowledge.embedded.KnowledgeEmbedded;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.exec.Executor;
import dev.vexelray.knowledge.index.BTreeIndex;
import dev.vexelray.knowledge.processor.EntityProcessor;
import dev.vexelray.knowledge.query.Planner;
import dev.vexelray.knowledge.runtime.ShardStarter;
import dev.vexelray.knowledge.raft.Raft;
import dev.vexelray.knowledge.replica.ShardReplica;
import dev.vexelray.knowledge.server.Server;
import dev.vexelray.knowledge.shard.ShardEngine;
import dev.vexelray.knowledge.storage.io.FileIO;
import dev.vexelray.knowledge.testkit.LocalDriver;
import dev.vexelray.knowledge.time.Hlc;
import dev.vexelray.knowledge.txn.Sequencer;
import dev.vexelray.knowledge.vector.Kernels;
import dev.vexelray.knowledge.wire.Wire;
import dev.vexelray.knowledge.workload.WorkloadServer;
import org.junit.jupiter.api.Test;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Timer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The architecture guards of slice 1 plan §9, by constant pool, over every module's main classes:
 *
 * <ol>
 *   <li>module dependencies point only downward (§5), and {@code knowledge-api} references only the JDK;</li>
 *   <li>no reflection or runtime discovery: {@code java.lang.reflect} (which holds {@code Proxy}),
 *       {@code Class.forName}, {@code ServiceLoader};</li>
 *   <li>no module but {@code knowledge-testkit} constructs a thread, an executor, a fork-join pool or a timer;</li>
 *   <li>nothing names {@code dev.vexelray.gui} or {@code dev.vexelray.framework}, not even as a string; and, since
 *       slice R (its rule 1), only the daemon and deployable modules name {@code dev.vexelray.runtime}.</li>
 * </ol>
 *
 * And slice R's (plan §9): rule 1 is guard 4 above; rule 2, no module names elektro-Q ({@code sibarum.elektroq}),
 * whose links are the runtime's; rule 3, no main code outside {@code knowledge-testkit} names it, the acceptance
 * binary included since W5; rule 4, guard 3 above, which now covers the daemon modules too: their threads are the
 * runtime's, never constructed.
 *
 * And slice 2's (plan §9): guard 5, {@code knowledge-api} JDK-only with the IR in it, is guard 1 over the API's
 * classes; guard 6, the code {@code knowledge-processor} generates references nothing but {@code knowledge-api}, the
 * JDK and its own package, and nothing reflective, over {@code knowledge-acceptance}'s generated classes; guard 7,
 * the processor is no module's runtime dependency, at the class level by guard 1 and at the POM level here.
 *
 * And slice 3's (plan §9): guard 8, generated graph metamodels obey guard 6: the scan finds them among
 * {@code knowledge-acceptance}'s generated classes by the graph type they declare.
 *
 * And slice 4's (plan §9): guard 9, no main code names the Vector API ({@code jdk.incubator.vector}) or calls
 * {@code Math.fma} or {@code StrictMath.fma}, so the kernels' one reduction order is the only one until §17 Q6 says
 * otherwise; guard 10, generated space metamodels obey guard 6, found by the space type they declare.
 *
 * And slice 5's (plan §9): guard 1, {@code knowledge-wire} joins the modules that know the runtime, for its
 * annotations, and so do {@code knowledge-client}, a runtime of its own, and
 * {@code knowledge-embedded}, which launches one; guard 2, the client names no server code, is
 * guard 1 over {@code knowledge-client}, which may name the protocol and the API alone; guard 3, every intrabuf record
 * in it declares BACKWARD or FULL (C-15).
 *
 * And slice 6's (plan §9): guard 1, only {@code Sequencer} makes or changes {@code Claims}.
 *
 * And slice 7's (plan §9): guard 1, {@code knowledge-raft} names {@code java.lang} and {@code java.util} only, and in
 * them no thread, lock, clock or random source, so that its outputs are a function of its inputs.
 *
 * Each guard is shown red on a planted violation in its own test, and quiet on look-alikes it must not flag.
 */
final class GuardsTest {

    /**
     * A module: the class the guards find it by, its package, and the engine packages it may name (its own and
     * everything below it in §5).
     */
    record Module(String name, Class<?> anchor, Set<String> may) {

        /** Its package: the last part of its name ({@code knowledge-index-vector} is {@code vector}). */
        String pkg() {
            return name.substring(name.lastIndexOf('-') + 1);
        }
    }

    static final List<Module> MODULES = List.of(
            new Module("knowledge-api", Id.class, Set.of("api")),
            new Module("knowledge-encoding", Keys.class, Set.of("encoding", "api")),
            new Module("knowledge-expr", Compiler.class, Set.of("expr", "encoding", "api")),
            // Compile time only: no other module may name it (guard 7 of slice 2 §9 at the class level).
            new Module("knowledge-processor", EntityProcessor.class, Set.of("processor", "expr", "encoding", "api")),
            new Module("knowledge-time", Hlc.class, Set.of("time", "api")),
            // The replication core (slice 7 plan §6.2): the JDK alone, and little of that (slice 7 guard 1).
            new Module("knowledge-raft", Raft.class, Set.of("raft")),
            // Authentication's mechanisms (M6 plan §6.2): no server code, so the client may name it.
            new Module("knowledge-auth", Scram.class, Set.of("auth", "time", "api")),
            new Module("knowledge-storage", FileIO.class, Set.of("storage", "encoding", "time", "api")),
            new Module("knowledge-index", BTreeIndex.class,
                    Set.of("index", "storage", "encoding", "time", "api")),
            new Module("knowledge-index-vector", Kernels.class,
                    Set.of("vector", "storage", "encoding", "time", "api")),
            new Module("knowledge-txn", Sequencer.class,
                    Set.of("txn", "raft", "vector", "index", "expr", "storage", "encoding", "time", "api")),
            new Module("knowledge-query", Planner.class,
                    Set.of("query", "txn", "vector", "index", "expr", "storage", "encoding", "time", "api")),
            new Module("knowledge-exec", Executor.class,
                    Set.of("exec", "query", "txn", "vector", "index", "expr", "storage", "encoding", "time", "api")),
            new Module("knowledge-shard", ShardEngine.class,
                    Set.of("shard", "auth", "exec", "query", "txn", "vector", "index", "expr", "storage", "encoding", "time",
                            "api")),
            // The protocol (slice 5 plan §6.1): the API, the row and IR codecs, and the runtime only for its annotations.
            new Module("knowledge-wire", Wire.class, Set.of("wire", "expr", "encoding", "api")),
            // The client (slice 5 plan §6.3): the protocol and the API, and no server code (slice 5 guard 2).
            new Module("knowledge-client", ClientEngine.class, Set.of("client", "auth", "wire", "expr", "encoding", "time", "api")),
            new Module("knowledge-testkit", LocalDriver.class,
                    Set.of("testkit", "raft", "auth", "shard", "exec", "query", "txn", "vector", "index", "expr", "storage", "encoding", "time",
                            "api")),
            new Module("knowledge-shard-runtime", ShardStarter.class,
                    Set.of("runtime", "auth", "wire", "shard", "exec", "query", "txn", "raft", "vector", "index", "expr",
                            "storage", "encoding", "time", "api")),
            new Module("knowledge-shard-replica", ShardReplica.class,
                    Set.of("replica", "runtime", "auth", "wire", "shard", "exec", "query", "txn", "vector", "index", "expr",
                            "storage", "encoding", "time", "api")),
            new Module("knowledge-server", Server.class,
                    Set.of("server", "replica", "runtime", "auth", "wire", "shard", "exec", "query", "txn", "vector", "index",
                            "expr", "storage", "encoding", "time", "api")),
            // A server and its client in one JVM (slice 5 plan §6.6): those two and the API, nothing beneath them.
            new Module("knowledge-embedded", KnowledgeEmbedded.class, Set.of("embedded", "server", "client", "api")),
            new Module("knowledge-acceptance", Workload.class,
                    Set.of("acceptance", "runtime", "auth", "shard", "exec", "query", "txn", "vector", "index", "expr", "storage",
                            "encoding", "time", "api")),
            new Module("knowledge-workload", WorkloadServer.class,
                    Set.of("workload", "acceptance", "embedded", "client", "server", "replica", "runtime", "auth", "wire",
                            "shard", "exec", "query", "txn", "vector", "index", "expr", "storage", "encoding", "time", "api")));

    static final String ENGINE = "dev/vexelray/knowledge/";

    // ---- the rules: each answers what in one class file breaks it ----

    /** Guard 1: engine packages {@code module} may not name, and, for {@code knowledge-api}, anything not the JDK. */
    static List<String> layering(Module module, ConstantPool pool) {
        List<String> found = new ArrayList<>();
        for (String c : pool.classes()) {
            if (c.startsWith(ENGINE)) {
                String pkg = c.substring(ENGINE.length(), c.indexOf('/', ENGINE.length()));
                if (!module.may().contains(pkg)) {
                    found.add(c);
                }
            } else if (module.pkg().equals("api") && !c.startsWith("java/")) {
                found.add(c);
            }
        }
        return found;
    }

    /** Guard 2: reflection and runtime discovery. */
    static List<String> reflection(ConstantPool pool) {
        List<String> found = new ArrayList<>();
        for (String c : pool.classes()) {
            if (c.startsWith("java/lang/reflect/") || c.startsWith("java/util/ServiceLoader")) {
                found.add(c);
            }
        }
        for (String m : pool.members()) {
            if (m.equals("java/lang/Class.forName")) {
                found.add(m);
            }
        }
        return found;
    }

    /** M6 guard 1: the JDK's crypto, which only knowledge-auth may name (A-10). */
    static List<String> crypto(ConstantPool pool) {
        List<String> found = new ArrayList<>();
        for (String c : pool.classes()) {
            if (c.startsWith("java/security/") || c.startsWith("javax/crypto/")) {
                found.add(c);
            }
        }
        return found;
    }

    /** Members whose use constructs a thread or something that owns threads. */
    static final Set<String> CONSTRUCTS_THREADS = Set.of(
            "java/lang/Thread.<init>", "java/lang/Thread.ofPlatform", "java/lang/Thread.ofVirtual",
            "java/lang/Thread.startVirtualThread",
            "java/util/concurrent/ThreadPoolExecutor.<init>", "java/util/concurrent/ScheduledThreadPoolExecutor.<init>",
            "java/util/concurrent/ForkJoinPool.<init>", "java/util/concurrent/ForkJoinPool.commonPool",
            "java/util/Timer.<init>");

    /** Guard 3: constructing threads, executors, pools or timers. Every {@code Executors} factory counts. */
    static List<String> threads(ConstantPool pool) {
        List<String> found = new ArrayList<>();
        for (String m : pool.members()) {
            if (CONSTRUCTS_THREADS.contains(m) || m.startsWith("java/util/concurrent/Executors.")
                    || m.startsWith("java/lang/Thread$Builder")) {
                found.add(m);
            }
        }
        return found;
    }

    /** The runtime, which only the daemon and deployable modules may name (slice R plan §9, rule 1). */
    static final String RUNTIME = "dev/vexelray/runtime";

    /** Names of the rest of the stack, which no engine module names. */
    static final List<String> NEVER = List.of("dev/vexelray/gui", "dev/vexelray/framework");

    /** The modules that know the runtime: its daemons, and the deployables built on them (slice R plan §3). */
    static final Set<String> KNOW_THE_RUNTIME = Set.of("knowledge-shard-runtime", "knowledge-shard-replica",
            "knowledge-server", "knowledge-acceptance", "knowledge-workload", "knowledge-wire", "knowledge-client",
            "knowledge-embedded");

    /** Whether a constant-pool entry names {@code pkg}: a whole package, with slashes or dots, not a prefix of one. */
    static boolean names(String entry, String pkg) {
        String slashed = entry.replace('.', '/');
        return slashed.contains(pkg + "/") || slashed.endsWith(pkg);
    }

    /**
     * Guard 4, now slice R's rule 1: the GUI and the framework, named anywhere, including as a string with dots; and
     * the runtime, named outside the modules that know it.
     */
    static List<String> stack(Module module, ConstantPool pool) {
        List<String> found = new ArrayList<>();
        for (String entry : pool.utf8()) {
            for (String f : NEVER) {
                if (names(entry, f)) {
                    found.add(entry);
                }
            }
            if (!KNOW_THE_RUNTIME.contains(module.name()) && names(entry, RUNTIME)) {
                found.add(entry);
            }
        }
        return found;
    }

    /** What marks a record as an intrabuf message in its class file: the annotation, kept as a descriptor. */
    static final String INTRABUF = "Lsibarum/intrabuf/annotation/IntrabufMessage;";

    /**
     * Slice 5's guard 3 (plan §9): an intrabuf record that does not declare a compatibility mode of BACKWARD or FULL
     * (C-15). The annotation is kept in the class file, its mode an enum constant by name; a record that leaves it
     * out is STRICT, which refuses the build next to it.
     */
    /**
     * M6's guard 4 (plan §9): every request a client sends ({@code up}) is named in the request-privilege table,
     * which says what it needs. What it leaves out.
     */
    static List<String> unnamed(List<Class<? extends Record>> up, java.util.Map<Class<? extends Record>, String> table) {
        return up.stream().filter(c -> !table.containsKey(c)).map(c -> c.getSimpleName() + " is not in the"
                + " request-privilege table").toList();
    }

    @Test
    void m6Guard4EveryRequestIsInThePrivilegeTable() {
        assertEquals(List.of(), unnamed(dev.vexelray.knowledge.wire.Wire.UP,
                dev.vexelray.knowledge.runtime.Requests.PRIVILEGE));
    }

    /** A request no table names. */
    record PlantedRequest(long id) {
    }

    @Test
    void m6Guard4SeesARequestTheTableDoesNotName() {
        assertEquals(1, unnamed(List.of(dev.vexelray.knowledge.wire.Get.class, PlantedRequest.class),
                dev.vexelray.knowledge.runtime.Requests.PRIVILEGE).size());
    }

    /**
     * Slice 6: a record of the wire that the client runtime's link does not list is dropped as it is sent, and its
     * request waits out its deadline. {@code @Connect} is kept in the class file, its lists as descriptors.
     */
    static List<String> unlinked(List<Class<? extends Record>> wire) {
        java.util.Collection<String> listed = ConstantPool.module(dev.vexelray.knowledge.client.ClientRuntime.class)
                .get("dev/vexelray/knowledge/client/ClientRuntime.class").utf8();
        return wire.stream().filter(c -> !listed.contains(c.descriptorString())).map(Class::getSimpleName).toList();
    }

    @Test
    void theClientsLinkCarriesEveryRecordOfTheWire() {
        assertEquals(List.of(), unlinked(dev.vexelray.knowledge.wire.Wire.UP));
        assertEquals(List.of(), unlinked(dev.vexelray.knowledge.wire.Wire.DOWN));
        assertEquals(List.of("PlantedRequest"), unlinked(List.of(dev.vexelray.knowledge.wire.Get.class,
                PlantedRequest.class)));
    }

    /** Slice 6: the embedder steps on its application's thread, so the rule on threads must read it. */
    @Test
    void theEmbedderIsReadByTheRuleOnThreads() {
        ConstantPool embedder = ConstantPool.module(module("knowledge-client").anchor())
                .get(ENGINE + "client/Embedder.class");
        assertEquals(List.of(), threads(embedder));
        assertTrue(!threads(ConstantPool.of(Planted.class)).isEmpty(), "one that did would be seen");
    }

    /**
     * Slice 7's guard 1: what {@code knowledge-raft} may not name: a file, a link, a clock, a thread, or a source of
     * randomness. Of the JDK it may name {@code java.lang} and {@code java.util} themselves, less what is one of those.
     */
    static List<String> impure(ConstantPool pool) {
        Set<String> not = Set.of("java/lang/Thread", "java/lang/ThreadLocal", "java/lang/Process",
                "java/lang/ProcessBuilder", "java/lang/Runtime", "java/util/Timer", "java/util/Random",
                "java/util/SplittableRandom", "java/util/UUID", "java/util/Date", "java/util/Calendar",
                "java/util/Scanner");
        List<String> found = new ArrayList<>();
        for (String c : pool.classes()) {
            String pkg = c.contains("/") ? c.substring(0, c.lastIndexOf('/')) : "";
            // What the compiler itself names: lambdas, string concatenation, records' methods, pattern switches.
            boolean compilers = pkg.equals("java/lang/invoke") || pkg.equals("java/lang/runtime");
            if (!c.startsWith("[") && (not.contains(c) || !compilers && !pkg.equals("java/lang")
                    && !pkg.equals("java/util") && !pkg.equals("java/util/function") && !pkg.equals("java/util/stream")
                    && !pkg.equals(ENGINE + "raft"))) {
                found.add(c);
            }
        }
        for (String m : pool.members()) {
            if (m.equals("java/lang/System.nanoTime") || m.equals("java/lang/System.currentTimeMillis")
                    || m.equals("java/lang/Math.random") || m.equals("java/lang/System.identityHashCode")) {
                found.add(m);
            }
        }
        return found;
    }

    @Test
    void slice7Guard1TheReplicationCoreIsAFunctionOfItsInputs() {
        List<String> found = new ArrayList<>();
        ConstantPool.module(Raft.class).forEach((file, pool) -> impure(pool).forEach(m -> found.add(file + " uses " + m)));
        assertEquals(List.of(), found);
    }

    /** What a core that is not one would name. */
    static final class PlantedCore {
        final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();

        long due() throws java.io.IOException {
            java.nio.file.Files.size(java.nio.file.Path.of("log"));
            return System.nanoTime() + new java.util.Random().nextInt() + java.time.Instant.now().getNano();
        }
    }

    @Test
    void slice7Guard1SeesFilesClocksLocksAndRandomness() {
        List<String> found = impure(ConstantPool.of(PlantedCore.class));
        for (String c : List.of("java/util/concurrent/locks/ReentrantLock", "java/io/IOException", "java/nio/file/Files",
                "java/util/Random", "java/time/Instant", "java/lang/System.nanoTime")) {
            assertTrue(found.contains(c), c + " in " + found);
        }
        assertTrue(impure(ConstantPool.of(dev.vexelray.knowledge.storage.log.LogWriter.class))
                .contains(ENGINE + "storage/io/FileIO"));
    }

    static final String CLAIMS = ENGINE + "txn/Claims";

    /** What makes or changes the claims (slice 6 plan §9, guard 1). */
    static final Set<String> CHANGES_CLAIMS = Set.of(CLAIMS + ".<init>", CLAIMS + ".grant", CLAIMS + ".release");

    /** Slice 6's guard 1: the claims made or changed by the class in {@code file}, unless it is the sequencer. */
    static List<String> claims(String file, ConstantPool pool) {
        String sequencer = ENGINE + "txn/Sequencer";
        if (file.equals(sequencer + ".class") || file.startsWith(sequencer + "$")) {
            return List.of();
        }
        return pool.members().stream().filter(CHANGES_CLAIMS::contains).sorted().toList();
    }

    @Test
    void slice6Guard1OnlyTheSequencerChangesClaims() {
        List<String> found = new ArrayList<>();
        ConstantPool.module(Sequencer.class).forEach((file, pool) -> claims(file, pool)
                .forEach(m -> found.add(file + " uses " + m)));
        assertEquals(List.of(), found);
    }

    /** The class is package-private, so the violation is the sequencer's own pool under another class's name. */
    @Test
    void slice6Guard1SeesAnotherClassChangingClaims() {
        ConstantPool sequencer = ConstantPool.of(Sequencer.class);
        assertEquals(CHANGES_CLAIMS, Set.copyOf(claims(ENGINE + "txn/Transaction.class", sequencer)));
        assertEquals(CHANGES_CLAIMS, Set.copyOf(claims(ENGINE + "txn/SequencerHelper.class", sequencer)));
        // Asking is allowed to anyone.
        assertEquals(List.of(), claims(ENGINE + "txn/Transaction.class",
                new ConstantPool(List.of(), Set.of(), Set.of(CLAIMS + ".claimed", CLAIMS + ".isEmpty"))));
    }

    static final String STORE = ENGINE + "storage/store/VersionStore";

    /** What applies a record, by the class in {@code file}, unless it is the replica or its sequencer. */
    static List<String> applies(String file, ConstantPool pool) {
        for (String may : List.of("txn/Replica", "txn/Sequencer")) {
            if (file.equals(ENGINE + may + ".class") || file.startsWith(ENGINE + may + "$")) {
                return List.of();
            }
        }
        return pool.members().stream().filter(m -> m.startsWith(STORE + ".apply") && !m.endsWith(".appliedIndex"))
                .sorted().toList();
    }

    /** Slice 7's guard 2: a record is applied once the core says that it is committed, and by nobody else. */
    @Test
    void slice7Guard2OnlyTheReplicaAndItsSequencerApplyRecords() {
        List<String> found = new ArrayList<>();
        ConstantPool.module(Sequencer.class).forEach((file, pool) -> applies(file, pool)
                .forEach(m -> found.add(file + " uses " + m)));
        assertEquals(List.of(), found);
    }

    @Test
    void slice7Guard2SeesAnotherClassApplyingThem() {
        ConstantPool sequencer = ConstantPool.of(Sequencer.class);
        assertEquals(List.of(STORE + ".apply"), applies(ENGINE + "txn/Shard.class", sequencer));
        assertEquals(List.of(STORE + ".apply"), applies(ENGINE + "txn/ReplicaHelper.class", sequencer));
    }

    static final String PEER = "Ldev/vexelray/runtime/link/Peer;";
    /** What asks which end a peer came by, and whether it has shown the key: {@code Replicator}'s own two. */
    static final Set<String> ASKS = Set.of("link", "heard");

    /**
     * Slice 7's guard 3: the handlers in a class of a message between replicas that do not ask, before they call
     * anything else with their peer, whether it is a replica's link. A runtime carries every message on every end it
     * accepts at, so a client could send these.
     */
    static List<String> unasked(java.lang.classfile.ClassModel type) {
        Set<String> between = new java.util.HashSet<>();
        dev.vexelray.knowledge.wire.Wire.PEERS.forEach(c -> between.add(c.descriptorString()));
        String own = type.thisClass().asInternalName();
        List<String> found = new ArrayList<>();
        for (java.lang.classfile.MethodModel m : type.methods()) {
            List<String> takes = m.methodTypeSymbol().parameterList().stream().map(p -> p.descriptorString()).toList();
            // Kept in the class file, and not for the program to see.
            boolean hears = m.findAttribute(java.lang.classfile.Attributes.runtimeInvisibleAnnotations())
                    .map(a -> a.annotations().stream().anyMatch(x -> x.className().stringValue()
                            .equals("Ldev/vexelray/runtime/api/Subscribe;"))).orElse(false);
            if (!hears || takes.isEmpty() || !between.contains(takes.getFirst())) {
                continue;
            }
            boolean asked = false;
            for (var e : m.code().orElseThrow()) {
                if (e instanceof java.lang.classfile.instruction.InvokeInstruction i
                        && i.typeSymbol().parameterList().stream().anyMatch(p -> p.descriptorString().equals(PEER))) {
                    asked = i.owner().asInternalName().equals(own) && ASKS.contains(i.name().stringValue());
                    break;
                }
            }
            if (!takes.contains(PEER) || !asked) {
                found.add(own.substring(own.lastIndexOf('/') + 1) + "." + m.methodName().stringValue());
            }
        }
        return found;
    }

    static java.lang.classfile.ClassModel model(Class<?> type) {
        try (java.io.InputStream in = type.getResourceAsStream(type.getName().substring(
                type.getPackageName().length() + 1) + ".class")) {
            return java.lang.classfile.ClassFile.of().parse(in.readAllBytes());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    @Test
    void slice7Guard3EveryHandlerOfAReplicasMessageAsksWhereItCameFrom() throws ClassNotFoundException {
        List<String> found = new ArrayList<>();
        int hearing = 0;
        for (String file : ConstantPool.module(dev.vexelray.knowledge.runtime.Replicator.class).keySet()) {
            Class<?> type = Class.forName(file.replace(".class", "").replace('/', '.'), false,
                    getClass().getClassLoader());
            found.addAll(unasked(model(type)));
        }
        for (java.lang.reflect.Method m : dev.vexelray.knowledge.runtime.Replicator.class.getDeclaredMethods()) {
            if (m.getParameterCount() > 0 && dev.vexelray.knowledge.wire.Wire.PEERS.contains(m.getParameterTypes()[0])) {
                hearing++;
            }
        }
        assertEquals(List.of(), found);
        assertEquals(dev.vexelray.knowledge.wire.Wire.PEERS.size(), hearing, "each of them has its handler, and was read");
    }

    /** Handlers that take what a client could send. */
    static final class PlantedHandlers {
        private final List<Object> heard = new ArrayList<>();

        private Object link(dev.vexelray.runtime.link.Peer from) {
            return from.end().equals("peers") ? from : null;
        }

        @dev.vexelray.runtime.api.Subscribe
        public void asks(dev.vexelray.knowledge.wire.PeerPing p, dev.vexelray.runtime.link.Peer from) {
            if (link(from) != null) {
                heard.add(p);
            }
        }

        @dev.vexelray.runtime.api.Subscribe
        public void doesNot(dev.vexelray.knowledge.wire.PeerAppend a, dev.vexelray.runtime.link.Peer from) {
            heard.add(a);
        }

        @dev.vexelray.runtime.api.Subscribe
        public void cannot(dev.vexelray.knowledge.wire.PeerVoted v) {
            heard.add(v);
        }
    }

    @Test
    void slice7Guard3SeesAHandlerThatDoesNotAsk() {
        assertEquals(List.of("GuardsTest$PlantedHandlers.cannot", "GuardsTest$PlantedHandlers.doesNot"),
                unasked(model(PlantedHandlers.class)).stream().sorted().toList());
    }

    /** What the ends between replicas do not list is dropped as it is sent, so they list all of it. */
    @Test
    void theReplicasLinksCarryEveryMessageBetweenThem() {
        java.util.Collection<String> listed = ConstantPool.module(dev.vexelray.knowledge.replica.ShardReplica.class)
                .get("dev/vexelray/knowledge/replica/ShardReplica.class").utf8();
        assertEquals(List.of(), dev.vexelray.knowledge.wire.Wire.PEERS.stream()
                .filter(c -> !listed.contains(c.descriptorString())).toList());
    }

    static List<String> compat(ConstantPool pool) {
        List<String> found = new ArrayList<>();
        if (pool.utf8().contains(INTRABUF) && !(pool.utf8().contains("compat")
                && (pool.utf8().contains("BACKWARD") || pool.utf8().contains("FULL")))) {
            found.add("an intrabuf record without compat = BACKWARD or FULL");
        }
        return found;
    }

    /** Slice R's rule 2: elektro-Q, named anywhere. Links are the runtime's, in its {@code -link} module. */
    static List<String> wire(ConstantPool pool) {
        List<String> found = new ArrayList<>();
        for (String entry : pool.utf8()) {
            if (names(entry, "sibarum/elektroq")) {
                found.add(entry);
            }
        }
        return found;
    }

    /** Slice R's rule 3: main code outside {@code knowledge-testkit} naming it. */
    static List<String> testkit(Module module, ConstantPool pool) {
        List<String> found = new ArrayList<>();
        if (module.name().equals("knowledge-testkit")) {
            return found;
        }
        for (String c : pool.classes()) {
            if (c.startsWith(ENGINE + "testkit/")) {
                found.add(c);
            }
        }
        return found;
    }

    /** Whether a class file is one the processor generated: a metamodel {@code <Record>_}, its types, a schema. */
    static boolean isGenerated(String file) {
        String name = file.substring(file.lastIndexOf('/') + 1).replace(".class", "");
        String outer = name.contains("$") ? name.substring(0, name.indexOf('$')) : name;
        return outer.endsWith("_") || outer.endsWith("Schema");
    }

    /** Whether a generated class is a graph metamodel: one that declares its graph's type (guard 8). */
    static boolean isGraphMetamodel(ConstantPool pool) {
        return pool.classes().contains(ENGINE + "api/entity/GraphType");
    }

    /** Whether a generated class is a space metamodel: one that declares its space's type (guard 10). */
    static boolean isSpaceMetamodel(ConstantPool pool) {
        return pool.classes().contains(ENGINE + "api/entity/SpaceType");
    }

    /**
     * Guard 9 (slice 4 plan §9): the Vector API, or a fused multiply-add, anywhere. The reduction order of §4 is the
     * only one until §17 Q6 decides otherwise; either would compute in another.
     */
    static List<String> otherReductions(ConstantPool pool) {
        List<String> found = new ArrayList<>();
        for (String c : pool.classes()) {
            if (c.startsWith("jdk/incubator/vector/")) {
                found.add(c);
            }
        }
        for (String m : pool.members()) {
            if (m.equals("java/lang/Math.fma") || m.equals("java/lang/StrictMath.fma")) {
                found.add(m);
            }
        }
        return found;
    }

    /** Guard 6: what generated code in package {@code pkg} names beyond the API, the JDK and its package. */
    static List<String> generated(String pkg, ConstantPool pool) {
        List<String> found = new ArrayList<>();
        for (String c : pool.classes()) {
            String owner = c.contains("/") ? c.substring(0, c.lastIndexOf('/')) : "";
            if (!c.startsWith("java/") && !c.startsWith(ENGINE + "api/") && !owner.equals(pkg)) {
                found.add(c);
            }
        }
        found.addAll(reflection(pool));
        return found;
    }

    /** Guard 7: each dependency on the processor in a POM that is not {@code test} or {@code provided} scope. */
    static List<String> processorAtRuntime(String pom) {
        List<String> found = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<dependency>(.*?)</dependency>",
                java.util.regex.Pattern.DOTALL).matcher(pom);
        while (m.find()) {
            String d = m.group(1);
            if (d.contains("<artifactId>knowledge-processor</artifactId>")
                    && !d.contains("<scope>test</scope>") && !d.contains("<scope>provided</scope>")) {
                found.add(d.strip().replaceAll("\\s+", " "));
            }
        }
        return found;
    }

    /** Every "module: class: finding" for {@code rule} over the main classes of {@code modules}. */
    static List<String> scan(List<Module> modules, Function<Module, Function<ConstantPool, List<String>>> rule) {
        List<String> found = new ArrayList<>();
        for (Module m : modules) {
            for (Map.Entry<String, ConstantPool> e : ConstantPool.module(m.anchor()).entrySet()) {
                for (String f : rule.apply(m).apply(e.getValue())) {
                    found.add(m.name() + ": " + e.getKey() + ": " + f);
                }
            }
        }
        return found;
    }

    // ---- the modules ----

    @Test
    void dependenciesPointDownwardAndTheApiIsJdkOnly() {
        List<String> v = scan(MODULES, m -> pool -> layering(m, pool));
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void noReflectionOrRuntimeDiscovery() {
        List<String> v = scan(MODULES, m -> GuardsTest::reflection);
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void onlyTheAuthModuleNamesTheJdksCrypto() {
        List<Module> others = MODULES.stream().filter(m -> !m.name().equals("knowledge-auth")).toList();
        List<String> v = scan(others, m -> GuardsTest::crypto);
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void onlyTheTestkitConstructsThreads() {
        List<Module> libraries = MODULES.stream().filter(m -> !m.name().equals("knowledge-testkit")).toList();
        List<String> v = scan(libraries, m -> GuardsTest::threads);
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void onlyTheDaemonAndDeployableModulesNameTheRuntimeAndNoneTheGuiOrTheFramework() {
        List<String> v = scan(MODULES, m -> pool -> stack(m, pool));
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void noModuleNamesElektroQ() {
        List<String> v = scan(MODULES, m -> GuardsTest::wire);
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void noMainCodeOutsideTheTestkitNamesIt() {
        List<String> v = scan(MODULES, m -> pool -> testkit(m, pool));
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void generatedCodeReferencesOnlyTheApiAndTheJdk() {
        List<String> v = new ArrayList<>();
        int scanned = 0;
        int graphs = 0;
        int spaces = 0;
        for (Map.Entry<String, ConstantPool> e : ConstantPool.module(Workload.class).entrySet()) {
            if (isGenerated(e.getKey())) {
                scanned++;
                graphs += isGraphMetamodel(e.getValue()) ? 1 : 0;
                spaces += isSpaceMetamodel(e.getValue()) ? 1 : 0;
                String pkg = e.getKey().substring(0, e.getKey().lastIndexOf('/'));
                generated(pkg, e.getValue()).forEach(f -> v.add(e.getKey() + ": " + f));
            }
        }
        assertTrue(scanned >= 14, "too few generated classes found: " + scanned);
        assertTrue(graphs >= 1, "guard 8: no generated graph metamodel found");
        assertTrue(spaces >= 2, "guard 10: too few generated space metamodels found: " + spaces);
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void noVectorApiAndNoFusedMultiplyAdd() {
        List<String> v = scan(MODULES, m -> GuardsTest::otherReductions);
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void theProcessorIsNoModulesRuntimeDependency() throws java.io.IOException {
        java.nio.file.Path root = java.nio.file.Path.of("..");
        String parent = java.nio.file.Files.readString(root.resolve("pom.xml"));
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<module>([a-z-]+)</module>").matcher(parent);
        List<String> v = new ArrayList<>();
        int poms = 0;
        while (m.find()) {
            if (!m.group(1).equals("knowledge-processor")) {
                poms++;
                processorAtRuntime(java.nio.file.Files.readString(root.resolve(m.group(1)).resolve("pom.xml")))
                        .forEach(d -> v.add(m.group(1) + ": " + d));
            }
        }
        assertTrue(poms >= 13, "too few modules found: " + poms);
        assertTrue(v.isEmpty(), String.join("\n", v));
    }

    @Test
    void theScanSeesEveryModule() {
        for (Module m : MODULES) {
            assertTrue(ConstantPool.module(m.anchor()).keySet().stream()
                            .anyMatch(f -> f.startsWith(ENGINE + m.pkg() + "/")),
                    m.name() + " has no classes where its anchor is");
        }
    }

    @Test
    void everyWireRecordDeclaresBackwardOrFull() {
        List<String> v = scan(List.of(module("knowledge-wire")), m -> GuardsTest::compat);
        assertTrue(v.isEmpty(), String.join("\n", v));
        long records = ConstantPool.module(Wire.class).values().stream().filter(p -> p.utf8().contains(INTRABUF))
                .count();
        assertTrue(records >= 40, "too few wire records found: " + records);
    }

    // ---- each guard red on a planted violation, quiet on look-alikes ----

    /** Violations of every guard, planted. Never run; only its constant pool is read. */
    @SuppressWarnings("unused")
    static final class Planted {
        static final String RUNTIME = "dev.vexelray.runtime.api.Daemon";
        static final String WIRE = "sibarum.elektroq.Netcode";

        static Object testkit() {
            return LocalDriver.class;
        }

        static Object upward() {
            return ShardEngine.class;
        }

        static Object notTheJdk() {
            return Test.class;
        }

        static Object forName() throws ClassNotFoundException {
            return Class.forName("dev.vexelray.knowledge.api.Id");
        }

        static Object proxy() {
            return java.lang.reflect.Proxy.class;
        }

        static Object digest() throws java.security.GeneralSecurityException {
            return java.security.MessageDigest.getInstance("SHA-256");
        }

        static Object mac() {
            return javax.crypto.Mac.class;
        }

        static Object loader() {
            return java.util.ServiceLoader.class;
        }

        static Object thread() {
            return new Thread(() -> { });
        }

        static Object virtual() {
            return Thread.ofVirtual();
        }

        static Object executor() {
            return Executors.newSingleThreadExecutor();
        }

        static Object pool() {
            return new ForkJoinPool();
        }

        static Object timer() {
            return new Timer();
        }
    }

    /** What the guards must not flag: same names, different owners, or no construction. */
    @SuppressWarnings("unused")
    static final class LookAlikes {
        static final String NEAR = "dev.vexelray.runtimes";
        static final String NEAR_WIRE = "sibarum.elektroquant";

        static Object charset() {
            return Charset.forName("UTF-8");
        }

        static Object current() {
            return Thread.currentThread();
        }

        static Object future() {
            return new CompletableFuture<>();
        }

        static double rounding(double x) {
            return Math.sqrt(x) + Math.abs(x);            // Math, but no fused multiply-add
        }

        static Object below() {
            return Id.class;
        }
    }

    /** Generated-looking code with violations of guard 6, planted. Never run. */
    @SuppressWarnings("unused")
    static final class Planted_ {
        static Object engine() {
            return ShardEngine.class;
        }

        static Object reflect() {
            return java.lang.reflect.Method.class;
        }

        static Object api() {
            return Id.class;
        }
    }

    @Test
    void guard6SeesGeneratedCodeNamingTheEngineOrReflection() {
        List<String> v = generated("dev/vexelray/knowledge/architecture", ConstantPool.of(Planted_.class));
        assertTrue(v.contains("dev/vexelray/knowledge/shard/ShardEngine"), v.toString());
        assertTrue(v.contains("java/lang/reflect/Method"), v.toString());
        assertTrue(v.stream().noneMatch(c -> c.startsWith(ENGINE + "api/")), "the API is allowed: " + v);
        assertTrue(isGenerated("p/Person_.class") && isGenerated("p/Person_$Type.class")
                && isGenerated("p/ShopSchema.class") && !isGenerated("p/Person.class"));
    }

    /** A graph-metamodel-looking class naming the engine, planted (guard 8). Never run. */
    @SuppressWarnings("unused")
    static final class PlantedGraph_ {
        static final dev.vexelray.knowledge.api.entity.GraphType TYPE = null;

        static Object engine() {
            return ShardEngine.class;
        }
    }

    @Test
    void guard8SeesAGraphMetamodelNamingTheEngine() {
        ConstantPool pool = ConstantPool.of(PlantedGraph_.class);
        assertTrue(isGenerated("p/Org_.class") && isGraphMetamodel(pool), "a graph metamodel is generated code");
        List<String> v = generated("dev/vexelray/knowledge/architecture", pool);
        assertEquals(List.of("dev/vexelray/knowledge/shard/ShardEngine"), v);
        assertTrue(!isGraphMetamodel(ConstantPool.of(Planted_.class)), "an entity metamodel is not a graph's");
    }

    /** A space-metamodel-looking class naming the engine, planted (guard 10). Never run. */
    @SuppressWarnings("unused")
    static final class PlantedSpace_ {
        static final dev.vexelray.knowledge.api.entity.SpaceType TYPE = null;

        static Object engine() {
            return ShardEngine.class;
        }
    }

    @Test
    void guard10SeesASpaceMetamodelNamingTheEngine() {
        ConstantPool pool = ConstantPool.of(PlantedSpace_.class);
        assertTrue(isGenerated("p/DocV1_.class") && isSpaceMetamodel(pool), "a space metamodel is generated code");
        assertEquals(List.of("dev/vexelray/knowledge/shard/ShardEngine"),
                generated("dev/vexelray/knowledge/architecture", pool));
        assertTrue(!isSpaceMetamodel(ConstantPool.of(PlantedGraph_.class)), "a graph metamodel is not a space's");
    }

    /**
     * Guard 9, planted: the Vector API and both fused multiply-adds. Compiled with the incubator module added (this
     * module's POM), never loaded: its constant pool is read from its class file.
     */
    @Test
    void guard9SeesTheVectorApiAndFusedMultiplyAdds() throws java.io.IOException {
        ConstantPool pool;
        try (java.io.InputStream in = GuardsTest.class.getResourceAsStream("PlantedSimd.class")) {
            pool = ConstantPool.read(in.readAllBytes());
        }
        List<String> v = otherReductions(pool);
        assertTrue(v.contains("jdk/incubator/vector/FloatVector"), v.toString());
        assertTrue(v.contains("java/lang/Math.fma"), v.toString());
        assertTrue(v.contains("java/lang/StrictMath.fma"), v.toString());
        assertEquals(List.of(), otherReductions(ConstantPool.of(LookAlikes.class)), "Math.sqrt is no reduction");
    }

    @Test
    void guard7SeesTheProcessorInACompileScope() {
        String pom = """
                <dependencies>
                    <dependency><groupId>g</groupId><artifactId>knowledge-processor</artifactId></dependency>
                    <dependency><groupId>g</groupId><artifactId>knowledge-processor</artifactId>
                        <scope>test</scope></dependency>
                    <dependency><groupId>g</groupId><artifactId>knowledge-processor</artifactId>
                        <scope>provided</scope></dependency>
                    <dependency><groupId>g</groupId><artifactId>knowledge-api</artifactId></dependency>
                </dependencies>""";
        assertEquals(1, processorAtRuntime(pom).size(), processorAtRuntime(pom).toString());
    }

    static final Module API = MODULES.getFirst();

    @Test
    void guard1SeesAnUpwardReferenceAndANonJdkReferenceInTheApi() {
        List<String> v = layering(API, ConstantPool.of(Planted.class));
        assertTrue(v.contains("dev/vexelray/knowledge/shard/ShardEngine"), v.toString());
        assertTrue(v.contains("org/junit/jupiter/api/Test"), v.toString());
        Module shard = MODULES.stream().filter(m -> m.name().equals("knowledge-shard")).findFirst().orElseThrow();
        assertTrue(layering(shard, ConstantPool.of(LookAlikes.class)).stream()
                .noneMatch(c -> c.startsWith(ENGINE + "api/")), "a downward reference is allowed");
    }

    @Test
    void m6Guard1SeesTheJdksCryptoNamed() {
        List<String> v = crypto(ConstantPool.of(Planted.class));
        assertTrue(v.contains("java/security/MessageDigest"), v.toString());
        assertTrue(v.contains("javax/crypto/Mac"), v.toString());
        assertEquals(List.of(), crypto(ConstantPool.of(LookAlikes.class)));
    }

    @Test
    void guard2SeesForNameProxyAndServiceLoader() {
        List<String> v = reflection(ConstantPool.of(Planted.class));
        assertTrue(v.contains("java/lang/Class.forName"), v.toString());
        assertTrue(v.contains("java/lang/reflect/Proxy"), v.toString());
        assertTrue(v.contains("java/util/ServiceLoader"), v.toString());
        assertEquals(List.of(), reflection(ConstantPool.of(LookAlikes.class)), "Charset.forName is not reflection");
    }

    @Test
    void guard3SeesThreadsExecutorsPoolsAndTimers() {
        List<String> v = threads(ConstantPool.of(Planted.class));
        for (String expected : List.of("java/lang/Thread.<init>", "java/lang/Thread.ofVirtual",
                "java/util/concurrent/Executors.newSingleThreadExecutor", "java/util/concurrent/ForkJoinPool.<init>",
                "java/util/Timer.<init>")) {
            assertTrue(v.contains(expected), expected + " not seen in " + v);
        }
        assertEquals(List.of(), threads(ConstantPool.of(LookAlikes.class)), "currentThread constructs nothing");
    }

    static Module module(String name) {
        return MODULES.stream().filter(m -> m.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void rule1SeesTheRuntimeNamedAsAStringOutsideTheModulesThatKnowIt() {
        assertEquals(List.of("dev.vexelray.runtime.api.Daemon"),
                stack(module("knowledge-shard"), ConstantPool.of(Planted.class)), "a library");
        for (String knows : KNOW_THE_RUNTIME) {
            assertEquals(List.of(), stack(module(knows), ConstantPool.of(Planted.class)), knows + " may");
        }
        assertEquals(List.of(), stack(module("knowledge-shard"), ConstantPool.of(LookAlikes.class)));
    }

    /** The GUI named in a daemon module, planted: no module may. Never run. */
    @SuppressWarnings("unused")
    static final class PlantedGui {
        static final String GUI = "dev.vexelray.gui.Window";
    }

    /** An intrabuf record that leaves its mode out, one that says STRICT, and one that says FULL. Never run. */
    @IntrabufMessage(name = "planted.Unsaid")
    record PlantedUnsaid(int x) {
    }

    @IntrabufMessage(name = "planted.Strict", compat = Compat.STRICT)
    record PlantedStrict(int x) {
    }

    @IntrabufMessage(name = "planted.Full", compat = Compat.FULL)
    record PlantedFull(int x) {
    }

    @Test
    void slice5Guard2SeesTheClientNamingServerCode() {
        List<String> v = layering(module("knowledge-client"), ConstantPool.of(Planted.class));
        assertTrue(v.contains("dev/vexelray/knowledge/shard/ShardEngine"), v.toString());
        assertEquals(List.of(), layering(module("knowledge-client"), ConstantPool.of(ClientLink.class)),
                "the protocol and the API are the client's to name");
    }

    @Test
    void slice5Guard3SeesAnIntrabufRecordNeitherBackwardNorFull() {
        assertEquals(1, compat(ConstantPool.of(PlantedUnsaid.class)).size(), "the mode left out");
        assertEquals(1, compat(ConstantPool.of(PlantedStrict.class)).size(), "STRICT");
        assertEquals(List.of(), compat(ConstantPool.of(PlantedFull.class)));
        assertEquals(List.of(), compat(ConstantPool.of(LookAlikes.class)), "no intrabuf record");
    }

    @Test
    void guard4SeesTheGuiEvenWhereTheRuntimeIsAllowed() {
        assertEquals(List.of("dev.vexelray.gui.Window"),
                stack(module("knowledge-shard-runtime"), ConstantPool.of(PlantedGui.class)));
    }

    @Test
    void rule2SeesElektroQNamedAsAString() {
        assertEquals(List.of("sibarum.elektroq.Netcode"), wire(ConstantPool.of(Planted.class)));
        assertEquals(List.of(), wire(ConstantPool.of(LookAlikes.class)));
    }

    @Test
    void rule3SeesTheTestkitInMainCodeOutsideIt() {
        assertEquals(List.of("dev/vexelray/knowledge/testkit/LocalDriver"),
                testkit(module("knowledge-server"), ConstantPool.of(Planted.class)));
        assertEquals(List.of(), testkit(module("knowledge-testkit"), ConstantPool.of(Planted.class)), "its own");
    }
}
