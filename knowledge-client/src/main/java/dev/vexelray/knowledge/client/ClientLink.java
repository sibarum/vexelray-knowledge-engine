package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.query.QueryTooLarge;
import dev.vexelray.knowledge.wire.Abandon;
import dev.vexelray.knowledge.wire.Alter;
import dev.vexelray.knowledge.wire.Began;
import dev.vexelray.knowledge.wire.Begin;
import dev.vexelray.knowledge.wire.CloseCursor;
import dev.vexelray.knowledge.wire.Commit;
import dev.vexelray.knowledge.wire.Delete;
import dev.vexelray.knowledge.wire.Describe;
import dev.vexelray.knowledge.wire.Described;
import dev.vexelray.knowledge.wire.Done;
import dev.vexelray.knowledge.wire.Embed;
import dev.vexelray.knowledge.wire.Ended;
import dev.vexelray.knowledge.wire.Explain;
import dev.vexelray.knowledge.wire.Get;
import dev.vexelray.knowledge.wire.Got;
import dev.vexelray.knowledge.wire.IdBlock;
import dev.vexelray.knowledge.wire.Ids;
import dev.vexelray.knowledge.wire.Insert;
import dev.vexelray.knowledge.wire.Inserted;
import dev.vexelray.knowledge.wire.NextPage;
import dev.vexelray.knowledge.wire.Page;
import dev.vexelray.knowledge.wire.Planned;
import dev.vexelray.knowledge.wire.Query;
import dev.vexelray.knowledge.wire.Refused;
import dev.vexelray.knowledge.wire.Register;
import dev.vexelray.knowledge.wire.Reparent;
import dev.vexelray.knowledge.wire.Scan;
import dev.vexelray.knowledge.wire.ScanIndex;
import dev.vexelray.knowledge.wire.ScanUnder;
import dev.vexelray.knowledge.wire.Snapshot;
import dev.vexelray.knowledge.wire.SpaceAt;
import dev.vexelray.knowledge.wire.Specs;
import dev.vexelray.knowledge.wire.Unembed;
import dev.vexelray.knowledge.wire.Update;
import dev.vexelray.knowledge.wire.Vector;
import dev.vexelray.knowledge.wire.VectorFound;
import dev.vexelray.runtime.api.Daemon;
import dev.vexelray.runtime.api.Subscribe;
import dev.vexelray.runtime.link.LinkState;
import sibarum.atchung.Sender;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;

/**
 * The client runtime's one daemon (slice 5 plan C-3): it holds the link to the server's accept end. The application's
 * threads, outside the runtime, send requests through its senders, each a publish from outside its round (G2), and
 * wait on a future that this daemon completes when the reply naming the request arrives. A refusal fails the future
 * with the server's text; a link that drops fails every request still waiting, since the server has abandoned the
 * session (C-6). Reconnection and resends are W3's.
 *
 * <p>Paced back to back, as the server's {@code Sessions} is: a caller waits on every reply.
 */
@Daemon(name = "client-link", frame = Daemon.BACK_TO_BACK)
public final class ClientLink {

    /** The connect end's name, and its link's key in {@link LinkState}. */
    public static final String END = "server";

    /**
     * How many replies may wait in a mailbox at once: one per request in flight, and an application may have many, as
     * commits sent with {@code commitAsync}.
     */
    static final int MAILBOX = 4096;

    private final Sender<Begin> begin;
    private final Sender<Snapshot> snapshot;
    private final Sender<Commit> commit;
    private final Sender<Abandon> abandon;
    private final Sender<Get> get;
    private final Sender<Insert> insert;
    private final Sender<Update> update;
    private final Sender<Delete> delete;
    private final Sender<Reparent> reparent;
    private final Sender<Embed> embed;
    private final Sender<Unembed> unembed;
    private final Sender<Vector> vector;
    private final Sender<SpaceAt> spaceAt;
    private final Sender<Scan> scan;
    private final Sender<ScanIndex> scanIndex;
    private final Sender<ScanUnder> scanUnder;
    private final Sender<Query> query;
    private final Sender<NextPage> nextPage;
    private final Sender<CloseCursor> closeCursor;
    private final Sender<Explain> explain;
    private final Sender<Alter> alter;
    private final Sender<Register> register;
    private final Sender<Describe> describe;
    private final Sender<Ids> ids;

    private final AtomicLong next = new AtomicLong();
    private final Map<Long, CompletableFuture<Record>> waiting = new ConcurrentHashMap<>();
    private volatile String lost;

    public ClientLink(Sender<Begin> begin, Sender<Snapshot> snapshot, Sender<Commit> commit, Sender<Abandon> abandon,
                      Sender<Get> get, Sender<Insert> insert, Sender<Update> update, Sender<Delete> delete,
                      Sender<Reparent> reparent, Sender<Embed> embed, Sender<Unembed> unembed, Sender<Vector> vector,
                      Sender<SpaceAt> spaceAt, Sender<Scan> scan, Sender<ScanIndex> scanIndex,
                      Sender<ScanUnder> scanUnder, Sender<Query> query, Sender<NextPage> nextPage,
                      Sender<CloseCursor> closeCursor, Sender<Explain> explain, Sender<Alter> alter,
                      Sender<Register> register, Sender<Describe> describe, Sender<Ids> ids) {
        this.begin = begin;
        this.snapshot = snapshot;
        this.commit = commit;
        this.abandon = abandon;
        this.get = get;
        this.insert = insert;
        this.update = update;
        this.delete = delete;
        this.reparent = reparent;
        this.embed = embed;
        this.unembed = unembed;
        this.vector = vector;
        this.spaceAt = spaceAt;
        this.scan = scan;
        this.scanIndex = scanIndex;
        this.scanUnder = scanUnder;
        this.query = query;
        this.nextPage = nextPage;
        this.closeCursor = closeCursor;
        this.explain = explain;
        this.alter = alter;
        this.register = register;
        this.describe = describe;
        this.ids = ids;
    }

    // ---- asking ----

    /**
     * Sends the request {@code make} builds with a new request id, and answers the future of its reply. A refusal
     * completes it exceptionally with an {@link EngineException} carrying the server's text.
     */
    public CompletableFuture<Record> send(LongFunction<Record> make) {
        String gone = lost;
        if (gone != null) {
            return CompletableFuture.failedFuture(new EngineException("link lost: " + gone));
        }
        long id = next.incrementAndGet();
        CompletableFuture<Record> reply = new CompletableFuture<>();
        waiting.put(id, reply);
        Record request = make.apply(id);
        switch (request) {
            case Begin r -> begin.send(r);
            case Snapshot r -> snapshot.send(r);
            case Commit r -> commit.send(r);
            case Abandon r -> abandon.send(r);
            case Get r -> get.send(r);
            case Insert r -> insert.send(r);
            case Update r -> update.send(r);
            case Delete r -> delete.send(r);
            case Reparent r -> reparent.send(r);
            case Embed r -> embed.send(r);
            case Unembed r -> unembed.send(r);
            case Vector r -> vector.send(r);
            case SpaceAt r -> spaceAt.send(r);
            case Scan r -> scan.send(r);
            case ScanIndex r -> scanIndex.send(r);
            case ScanUnder r -> scanUnder.send(r);
            case Query r -> query.send(r);
            case NextPage r -> nextPage.send(r);
            case CloseCursor r -> closeCursor.send(r);
            case Explain r -> explain.send(r);
            case Alter r -> alter.send(r);
            case Register r -> register.send(r);
            case Describe r -> describe.send(r);
            case Ids r -> ids.send(r);
            default -> {
                waiting.remove(id);
                throw new IllegalArgumentException("not a request this client sends: " + request);
            }
        }
        return reply;
    }

    /**
     * Asks: sends the request and waits for its reply, of type {@code reply}, at most {@code withinMillis}.
     *
     * @throws EngineException if it is refused, the link is lost, or no reply comes in time
     */
    public <R extends Record> R ask(Class<R> reply, long withinMillis, LongFunction<Record> make) {
        return await(reply, withinMillis, send(make));
    }

    /** Waits for a reply already asked for. */
    public static <R extends Record> R await(Class<R> reply, long withinMillis, CompletableFuture<Record> future) {
        Record r;
        try {
            r = future.get(withinMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EngineException("interrupted waiting for the server", e);
        } catch (ExecutionException e) {
            // Thrown again on the caller's thread, as the engine in process would throw it there.
            if (e.getCause() instanceof QueryTooLarge x) {
                throw new QueryTooLarge(x.getMessage());
            }
            if (e.getCause() instanceof EngineException x) {
                throw new EngineException(x.getMessage(), x);
            }
            throw new EngineException("the server's answer failed: " + e.getCause(), e.getCause());
        } catch (TimeoutException e) {
            throw new EngineException("no answer from the server within " + withinMillis + " ms (its deadline)", e);
        }
        if (!reply.isInstance(r)) {
            throw new EngineException("the server answered " + r.getClass().getSimpleName() + ", not "
                    + reply.getSimpleName());
        }
        return reply.cast(r);
    }

    private void complete(long id, Record reply) {
        CompletableFuture<Record> f = waiting.remove(id);
        if (f != null) {
            f.complete(reply);
        }
    }

    // ---- hearing ----

    @Subscribe(capacity = MAILBOX)
    public void done(Done r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void began(Began r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void got(Got r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void inserted(Inserted r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void page(Page r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void planned(Planned r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void vectorFound(VectorFound r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void ended(Ended r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void described(Described r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void idBlock(IdBlock r) {
        complete(r.id(), r);
    }

    @Subscribe(capacity = MAILBOX)
    public void refused(Refused r) {
        CompletableFuture<Record> f = waiting.remove(r.id());
        if (f != null) {
            f.completeExceptionally(Specs.exception(r));
        }
    }

    /** The link dropped or closed: every request still waiting has lost its session. */
    @Subscribe(key = END)
    public void link(LinkState state) {
        switch (state.state()) {
            case LinkState.CONNECTED -> lost = null;
            case LinkState.DISCONNECTED, LinkState.LOST, LinkState.CLOSED, LinkState.REFUSED -> {
                lost = state.state() + (state.why().isEmpty() ? "" : ": " + state.why());
                EngineException x = new EngineException("link lost: " + lost);
                waiting.keySet().forEach(id -> {
                    CompletableFuture<Record> f = waiting.remove(id);
                    if (f != null) {
                        f.completeExceptionally(x);
                    }
                });
            }
            default -> {
            }
        }
    }
}
