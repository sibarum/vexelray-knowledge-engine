package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.Changefeed;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.FeedOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Definitions;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.SessionLost;
import dev.vexelray.knowledge.api.security.Credentials;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.Txn;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.entity.Schema;
import dev.vexelray.knowledge.wire.AskCoverage;
import dev.vexelray.knowledge.wire.AskReplicas;
import dev.vexelray.knowledge.wire.ReplicaList;
import dev.vexelray.knowledge.wire.ReplicaSpec;
import dev.vexelray.knowledge.wire.Began;
import dev.vexelray.knowledge.wire.CoverageFound;
import dev.vexelray.knowledge.wire.Describe;
import dev.vexelray.knowledge.wire.Described;
import dev.vexelray.knowledge.wire.Ended;
import dev.vexelray.knowledge.wire.IdBlock;
import dev.vexelray.knowledge.wire.Ids;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.TakeWork;
import dev.vexelray.knowledge.wire.Wire;
import dev.vexelray.knowledge.wire.WorkList;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The engine over a link (slice 5 plan §6.3): every call is a request through the client runtime's {@link ClientLink}
 * and a wait for its reply, so an application calls it as it would call the engine in its own process.
 *
 * <p><b>Read-your-writes (§6.4).</b> The client keeps the highest commit timestamp it has seen, from its own commits
 * and schema changes, and sends it with each begin as the session's floor; the server refuses a snapshot below it. So a
 * transaction begun after a commit returned sees that commit, whichever server it reaches. A transaction begun at a
 * trusted snapshot asks for a time it chose, and carries no floor.
 *
 * <p><b>Entities</b> are encoded and decoded here, with the codecs of the schema this client registered; the server
 * has the tables. Stored table definitions are cached until this client changes the schema: a column another client
 * adds is seen once this client registers or alters again, as a refused row tells it to.
 *
 * <p><b>A link that drops</b> (C-6, slice 7 plan N-10): calls wait for it to be back, and go on where they were. If that
 * takes so long that the server has given up the session, or it is another server's by then, a transaction or cursor of
 * it fails with {@link SessionLost}, and a commit whose outcome was lost is settled by its key ({@link ClientLink}).
 * Every commit carries a key: the caller's, or one this client makes. {@link #run} begins again by itself.
 *
 * <p><b>New IDs</b> (C-11) come from blocks this client holds, a block per table ({@link IdBlocks}), so an insert
 * needs no answer to know its ID and does not wait for one ({@link ClientTxn}).
 *
 * <p><b>Micro-commits</b> ({@link #stream}): at most {@link CommitStream#INFLIGHT} open at once from all of this
 * engine's streams, the limit of its one session on the server.
 *
 * <p>Thread-safe: each call is its own request. A {@link Txn} is used by one thread at a time, as in process.
 */
public final class ClientEngine implements Engine {

    /** How long a call waits for its reply by default, and the deadline its request carries. */
    public static final long WITHIN_MILLIS = 60_000;

    final ClientLink link;
    final long within;
    final int page;
    final Entities entities = new Entities();
    private final AutoCloseable onClose;
    private final Map<String, TableDef> tables = new ConcurrentHashMap<>();
    private final Map<Integer, TableDef> classifiers = new ConcurrentHashMap<>();
    private final Map<String, TableDef> indexes = new ConcurrentHashMap<>();
    private final AtomicReference<Timestamp> floor = new AtomicReference<>();
    private final AtomicLong txns = new AtomicLong();
    private final AtomicLong cursors = new AtomicLong();
    private final AtomicLong feeds = new AtomicLong();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final long keyPrefix =
            java.nio.ByteBuffer.wrap(dev.vexelray.knowledge.auth.Crypto.secretEntropy().bytes(8)).getLong();
    private final AtomicLong keys = new AtomicLong();
    /** The blocks inserts, new references and streams take new IDs from (C-11). */
    final IdBlocks ids;
    /** Micro-commits open without an outcome, from all this engine's streams: its session's limit (C-12). */
    final java.util.concurrent.Semaphore streaming = new java.util.concurrent.Semaphore(CommitStream.INFLIGHT);

    /**
     * The engine over {@code link}, whose runtime {@code onClose} stops.
     *
     * @param within how long a call waits for its reply, in milliseconds
     * @param page   the rows a page of a scan or query holds (C-14)
     */
    public ClientEngine(ClientLink link, AutoCloseable onClose, long within, int page) {
        this.link = link;
        this.onClose = onClose;
        this.within = within;
        this.page = page;
        this.ids = new IdBlocks((table, count) -> link.send(id -> new Ids(id, within, table, count))
                .thenApply(r -> ((IdBlock) r).ids().stream().map(Specs::id).toList()), IdBlocks.BLOCK, within);
    }

    /** The engine over {@code link} with the default deadline and page. */
    public ClientEngine(ClientLink link, AutoCloseable onClose) {
        this(link, onClose, WITHIN_MILLIS, Wire.PAGE_ROWS);
    }

    /**
     * The engine over a client runtime launched from {@code wiring}, which {@code stop} stops: what
     * {@link KnowledgeClient#connect(String)} answers, and what a test that launches the runtime itself uses.
     *
     * @throws IllegalStateException if the runtime has not built its link
     */
    public static ClientEngine over(ClientRuntimeWiring wiring, AutoCloseable stop) {
        return over(wiring, stop, null);
    }

    /**
     * {@link #over(ClientRuntimeWiring, AutoCloseable)}, logged in with {@code credentials}, or as the owner over an
     * in-VM link if null (M6 plan A-8, A-12). Waits for the login; one refused stops the runtime.
     *
     * @throws EngineException if the login is refused, or takes longer than {@link KnowledgeClient#START}
     */
    public static ClientEngine over(ClientRuntimeWiring wiring, AutoCloseable stop, Credentials credentials) {
        ClientLink link = wiring.clientLink();
        if (link == null) {
            throw new IllegalStateException("the client runtime has not started");
        }
        try {
            link.login(credentials).get(KnowledgeClient.START.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException | java.util.concurrent.ExecutionException
                 | java.util.concurrent.TimeoutException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            try {
                stop.close();
            } catch (Exception closing) {
                e.addSuppressed(closing);
            }
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new EngineException(e instanceof java.util.concurrent.TimeoutException
                    ? "no login within " + KnowledgeClient.START : cause.getMessage(), cause);
        } finally {
            if (credentials != null) {
                credentials.wipe();
            }
        }
        return new ClientEngine(link, () -> {
            link.leave();
            stop.close();
        });
    }

    // ---- the floor ----

    /** The client runtime's link daemon, which this engine asks through. */
    public ClientLink link() {
        return link;
    }

    /** The highest commit timestamp this client has seen; null before its first. */
    public Timestamp floor() {
        return floor.get();
    }

    /** Raises the floor to what {@code o} committed at, if it committed. */
    Outcome saw(Outcome o) {
        Outcome c = o instanceof Outcome.Duplicate d ? d.original() : o;
        if (c instanceof Outcome.Committed k && k.commitTs() != null) {
            sawAt(k.commitTs());
        }
        return o;
    }

    /** Raises the floor to {@code ts}: a commit or watermark a feed gave (C-7). */
    void sawAt(Timestamp ts) {
        floor.accumulateAndGet(ts, (a, b) -> a == null || b.compareTo(a) > 0 ? b : a);
    }

    long nextFeed() {
        return feeds.incrementAndGet();
    }

    long nextCursor() {
        return cursors.incrementAndGet();
    }

    /**
     * A new idempotency key, for a commit the caller gave none (C-6): this client's random prefix, then a count, so a
     * commit can be settled by its key after a lost link without a key from another client ever matching it.
     */
    byte[] newKey() {
        return java.nio.ByteBuffer.allocate(16).putLong(keyPrefix).putLong(keys.incrementAndGet()).array();
    }

    // ---- the schema ----

    /**
     * Forgets the table definitions this client has read, so the next use reads them again (M6 plan W6). They are kept
     * until this client changes the schema; an application whose schema another client changes, as a limited role
     * whose tables an admin alters, calls this after each such change.
     */
    public void forgetSchema() {
        changed();
    }

    private void changed() {
        tables.clear();
        classifiers.clear();
        indexes.clear();
        ids.forget();
    }

    @Override
    public Outcome ddl(Ddl ddl) {
        try {
            return saw(Specs.outcome(link.ask(Ended.class, within, id -> Specs.alter(id, within, ddl)).outcome()));
        } finally {
            changed();
        }
    }

    @Override
    public Outcome register(Schema schema) {
        Outcome o = register(Definitions.of(schema));
        if (o.committed()) {
            entities.add(schema.types(), schema.extensions());
        }
        return o;
    }

    @Override
    public void use(Schema schema) {
        entities.add(schema.types(), schema.extensions());
    }

    @Override
    public Outcome register(Definitions definitions) {
        try {
            return saw(Specs.outcome(link.ask(Ended.class, within, id -> Specs.register(id, within, definitions))
                    .outcome()));
        } finally {
            changed();
        }
    }

    private Described describe(String kind, String name) {
        return link.ask(Described.class, within, id -> new Describe(id, within, kind, name));
    }

    /** Not over a link yet: the handshake and the security requests are M6's W4. */
    @Override
    public dev.vexelray.knowledge.api.security.Security security() {
        return new ClientSecurity(link, within, this::changed);
    }

    @Override
    public dev.vexelray.knowledge.api.Replicas replicas() {
        return new dev.vexelray.knowledge.api.Replicas() {
            @Override
            public java.util.List<dev.vexelray.knowledge.api.ReplicaInfo> list() {
                return link.ask(ReplicaList.class, within, id -> new AskReplicas(id, within)).replicas().stream()
                        .map(ReplicaSpec::info).toList();
            }

            @Override
            public int handOver(int to) {
                return link.ask(ReplicaList.class, within,
                        id -> new dev.vexelray.knowledge.wire.HandOver(id, within, to)).next();
            }
        };
    }

    @Override
    public Optional<TableDef> table(String name) {
        TableDef t = tables.get(name);
        if (t != null) {
            return Optional.of(t);
        }
        Optional<TableDef> found = Optional.ofNullable(Specs.table(describe("table", name).table()));
        found.ifPresent(d -> tables.put(name, d));
        return found;
    }

    /** The table {@code name}, which must exist. */
    TableDef tableNamed(String name) {
        return table(name).orElseThrow(() -> new EngineException("table " + name + " does not exist"));
    }

    /** The table whose rows have IDs of {@code classifier}. */
    TableDef tableOf(int classifier) {
        TableDef t = classifiers.get(classifier);
        if (t != null) {
            return t;
        }
        TableDef found = Specs.table(describe("classifier", Integer.toString(classifier)).table());
        if (found == null) {
            throw new EngineException("no table has classifier " + classifier);
        }
        classifiers.put(classifier, found);
        return found;
    }

    /** The table index {@code name} is of. */
    TableDef tableOfIndex(String name) {
        TableDef t = indexes.get(name);
        if (t != null) {
            return t;
        }
        TableDef found = Specs.table(describe("index", name).table());
        if (found == null) {
            throw new EngineException("no index " + name);
        }
        indexes.put(name, found);
        return found;
    }

    @Override
    public Optional<GraphDef> graph(String name) {
        return Optional.ofNullable(Specs.graph(describe("graph", name).graph()));
    }

    @Override
    public Optional<EmbeddingDef> embedding(String key) {
        return Optional.ofNullable(Specs.space(describe("embedding", key).space()));
    }

    /** One lost with its link stays leased on the server, and is handed out again once its lease ends. */
    @Override
    public java.util.List<dev.vexelray.knowledge.api.vector.EmbedWork> take(String space, int n) {
        return link.ask(WorkList.class, within, id -> new TakeWork(id, within, space, n)).work().stream()
                .map(Specs::work).toList();
    }

    @Override
    public dev.vexelray.knowledge.api.vector.CoverageInfo coverage(String space) {
        return Specs.coverage(link.ask(CoverageFound.class, within, id -> new AskCoverage(id, within, space)));
    }

    // ---- transactions ----

    @Override
    public Txn begin(TxnOptions options) {
        if (closed.get()) {
            throw new EngineException("the engine is closed");
        }
        long until = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(within);
        while (true) {
            long txn = txns.incrementAndGet();
            long session = link.session();
            Timestamp at = options.trustedSnapshot() == null ? floor.get() : null;
            var began = link.send(session, id -> Specs.begin(id, within, txn, options, at));
            try {
                Began b = ClientLink.await(Began.class, Math.max(1, (until - System.nanoTime()) / 1_000_000), began);
                return new ClientTxn(this, txn, Specs.timestamp(b.snapshot()), session);
            } catch (SessionLost e) {
                // Nothing was open in it yet, so it is begun in the new one.
                if (System.nanoTime() >= until) {
                    throw e;
                }
            } catch (EngineException e) {
                if (!began.isDone()) {
                    link.forsake(began, txn);
                }
                throw e;
            }
        }
    }

    @Override
    public <T> T run(dev.vexelray.knowledge.api.RunOptions options, java.util.function.Function<Txn, T> work) {
        return dev.vexelray.knowledge.api.Attempts.run(this, options, this::newKey, work);
    }

    @Override
    public Optional<Outcome> settle(byte[] key) {
        if (key == null || key.length == 0) {
            throw new EngineException("only a commit with an idempotency key can be settled");
        }
        try {
            return Optional.of(saw(Specs.outcome(link.ask(Ended.class, within,
                    id -> new dev.vexelray.knowledge.wire.Settle(id, within, key)).outcome())));
        } catch (SessionLost notApplied) {
            return Optional.empty();        // what a key decided as not applied is answered with
        }
    }

    @Override
    public CommitStream stream() {
        if (closed.get()) {
            throw new EngineException("the engine is closed");
        }
        return new ClientCommitStream(this);
    }

    @Override
    public Changefeed feed(FeedOptions options) {
        if (closed.get()) {
            throw new EngineException("the engine is closed");
        }
        return new ClientChangefeed(this, options);
    }

    /** Stops the client runtime; what was open on the server is abandoned with the link. */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            onClose.close();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new EngineException("the client runtime did not close: " + e.getMessage(), e);
        }
    }
}
