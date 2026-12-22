package dev.vexelray.knowledge.client;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitStream;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.Engine;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.api.entity.SpaceType;
import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.api.vector.Vec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * Fills an asynchronous embedding version (architecture.md §5.5, slice 6 plan §6.7): takes entities that lack their
 * current vector, runs the application's model on their sources, and sends the vectors back. It works on any
 * {@link Engine}, in process or over a link, and owns no thread: the application calls {@link #step} on one of its own.
 *
 * {@snippet :
 * try (Embedder e = Embedder.of(engine, DocV2_.TYPE, texts -> model.embed(texts))) {
 *     while (running) {
 *         if (!e.step()) {
 *             pause();                     // nothing waits for a vector: come back in a moment
 *         }
 *     }
 * }
 * }
 *
 * <p>Several may fill one version at once, in one process or in many: each is handed different entities. One that
 * stops midway loses nothing, since what it had taken is handed out again when its lease ends. A vector whose entity
 * changed while the model ran is refused by the engine, and the entity comes round again with its new text; that is
 * counted ({@link #refused}) and needs nothing from the application.
 *
 * <p>Its role needs {@code EMBED} on the version's tables, or {@code UPDATE}, and {@code SELECT} on the source columns.
 *
 * <p>Used by one thread at a time. The counts may be read by any.
 */
public final class Embedder implements AutoCloseable {

    /** How many entities a step takes unless told otherwise. */
    public static final int BATCH = 32;

    /** Of how many entities that failed the count is kept, the earliest forgotten first. */
    private static final int REMEMBERED = 10_000;

    /** Told, from within {@link #step}, of an entity that got no vector. */
    @FunctionalInterface
    public interface Failures {

        /**
         * @param work  the entity, with the sources the model was given
         * @param times how often it has failed here since it last succeeded, this time included
         * @param why   what the model threw, what was wrong with its vector, or why the engine refused it
         */
        void failed(EmbedWork work, int times, RuntimeException why);
    }

    private record Entity(String table, Id id) {
    }

    private record Failed(EmbedWork work, RuntimeException why) {
    }

    private final Engine engine;
    private final EmbeddingDef space;
    private final Function<List<Row>, List<Vec>> model;
    private final CommitStream stream;
    private int batch = BATCH;
    private String instruction;
    private Failures listener = (work, times, why) -> {
    };
    /** How often each entity has failed since its last vector landed. */
    private final Map<Entity, Integer> times = new LinkedHashMap<>();

    /** Vectors that failed, and entities whose vector landed after a failure: from the threads that end the commits. */
    private final ConcurrentLinkedQueue<Failed> unsent = new ConcurrentLinkedQueue<>();
    private final ConcurrentLinkedQueue<Entity> done = new ConcurrentLinkedQueue<>();
    private final AtomicLong landed = new AtomicLong();
    private final AtomicLong refused = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    private Embedder(Engine engine, EmbeddingDef space, Function<List<Row>, List<Vec>> model) {
        this.engine = Objects.requireNonNull(engine, "engine");
        this.space = space;
        this.model = Objects.requireNonNull(model, "model");
        if (space.synchronous()) {
            throw new EngineException("embedding " + space.key() + " is synchronous: its vectors are written with its"
                    + " entities, not by an embedder");
        }
        this.stream = engine.stream();
    }

    /**
     * Fills {@code space}, whose one source is text, with {@code model}: given texts, a vector for each, in their order.
     * A null source is given as the empty text.
     *
     * @throws EngineException if the version is synchronous, or its source is not one text column
     */
    public static Embedder of(Engine engine, SpaceType space, Function<List<String>, List<Vec>> model) {
        EmbeddingDef def = space.embedding();
        Objects.requireNonNull(model, "model");
        if (def.sources().size() != 1) {
            throw new EngineException("embedding " + def.key() + " has the sources " + def.sources()
                    + ": a model of texts takes one, so use ofRows");
        }
        for (String table : def.tables()) {
            TableDef t = engine.table(table).orElseThrow(() -> new EngineException("no table " + table));
            ColumnType type = t.columns().get(t.columnIndex(def.sources().getFirst())).type();
            if (type != ColumnType.TEXT) {
                throw new EngineException("embedding " + def.key() + "'s source in " + table + " is " + type
                        + ", not text: use ofRows");
            }
        }
        return new Embedder(engine, def, rows -> model.apply(rows.stream()
                .map(r -> r.get(0) == null ? "" : (String) r.get(0)).toList()));
    }

    /**
     * Fills {@code space} with {@code model}: given each entity's sources, in the order the version declares them, a
     * vector for each, in their order.
     *
     * @throws EngineException if the version is synchronous
     */
    public static Embedder ofRows(Engine engine, SpaceType space, Function<List<Row>, List<Vec>> model) {
        return new Embedder(engine, space.embedding(), model);
    }

    /** Takes at most {@code n} entities a step, and gives the model at most as many at once. */
    public Embedder batch(int n) {
        if (n < 1) {
            throw new IllegalArgumentException("a batch has at least one entity, not " + n);
        }
        this.batch = n;
        return this;
    }

    /** Stores {@code instruction} with each vector: what the model was told to do with the text, if anything. */
    public Embedder instruction(String instruction) {
        this.instruction = instruction;
        return this;
    }

    /** Tells {@code listener} of each entity that gets no vector. It comes round again when its lease ends. */
    public Embedder onFailure(Failures listener) {
        this.listener = Objects.requireNonNull(listener, "listener");
        return this;
    }

    /**
     * Takes a batch, runs the model on it on this thread, and sends the vectors without waiting for them to land.
     * Answers whether there was anything to do.
     *
     * <p>If the model throws, or does not give a vector for each entity, each of the batch is tried alone, so that one
     * it cannot embed keeps no vector from the others. One that fails alone is told to {@link #onFailure}, and left for
     * when its lease ends.
     *
     * @throws EngineException if no work can be taken, or nothing can be sent, as when the version is retired, the role
     *                         may not embed it, or the link is lost. What was taken comes round again
     */
    public boolean step() {
        settle();
        List<EmbedWork> work = engine.take(space.key(), batch);
        if (work.isEmpty()) {
            return false;
        }
        List<Vec> vectors;
        try {
            vectors = run(work);
        } catch (RuntimeException e) {
            if (work.size() == 1) {
                fail(work.getFirst(), e);
                return true;
            }
            for (EmbedWork w : work) {
                Vec v;
                try {
                    v = run(List.of(w)).getFirst();
                } catch (RuntimeException alone) {
                    fail(w, alone);
                    continue;
                }
                send(w, v);
            }
            return true;
        }
        for (int i = 0; i < work.size(); i++) {
            send(work.get(i), vectors.get(i));
        }
        return true;
    }

    /** The model's vectors for {@code work}, one for each, each fit for the version. */
    private List<Vec> run(List<EmbedWork> work) {
        List<Vec> out = model.apply(work.stream().map(EmbedWork::sources).toList());
        if (out == null || out.size() != work.size()) {
            throw new EngineException("the model gave " + (out == null ? "nothing" : out.size() + " vectors") + " for "
                    + work.size() + " entities");
        }
        for (Vec v : out) {
            if (v == null || v.type() != space.type() || v.dims() != space.dims()) {
                throw new EngineException("the model gave " + (v == null ? "no vector" : "a vector of " + v.dims() + " "
                        + v.type()) + ", and embedding " + space.key() + " holds " + space.dims() + " " + space.type());
            }
        }
        return new ArrayList<>(out);
    }

    /** One vector is one micro-commit, so one that is refused takes no other with it. */
    private void send(EmbedWork w, Vec v) {
        boolean before = times.containsKey(new Entity(w.table(), w.id()));
        stream.send(List.of(Write.embed(w, space.key(), v, instruction))).whenComplete((o, x) -> {
            if (x != null) {
                Throwable cause = x instanceof CompletionException && x.getCause() != null ? x.getCause() : x;
                failed(w, cause instanceof RuntimeException r ? r : new EngineException("the vector was not written",
                        cause));
            } else if (o.committed()) {
                landed.incrementAndGet();
                if (before) {
                    done.add(new Entity(w.table(), w.id()));
                }
            } else if (o instanceof Outcome.ConstraintViolated c) {
                failed(w, new EngineException("the vector was refused: " + c.constraint()));
            } else {
                refused.incrementAndGet();          // stale, in conflict or claimed: it comes round again
            }
        });
    }

    private void failed(EmbedWork w, RuntimeException why) {
        failed.incrementAndGet();
        unsent.add(new Failed(w, why));
    }

    private void fail(EmbedWork w, RuntimeException why) {
        failed.incrementAndGet();
        tell(w, why);
    }

    private void tell(EmbedWork w, RuntimeException why) {
        int n = times.merge(new Entity(w.table(), w.id()), 1, Integer::sum);
        if (times.size() > REMEMBERED) {
            times.remove(times.keySet().iterator().next());
        }
        listener.failed(w, n, why);
    }

    /** Takes in how the vectors sent have ended, on the caller's thread. */
    private void settle() {
        for (Entity e; (e = done.poll()) != null; ) {
            times.remove(e);
        }
        for (Failed f; (f = unsent.poll()) != null; ) {
            tell(f.work(), f.why());
        }
    }

    /** How many vectors have been committed. */
    public long landed() {
        return landed.get();
    }

    /** How many the engine refused because the entity had changed, was gone or was claimed. */
    public long refused() {
        return refused.get();
    }

    /** How many entities got no vector from the model, or none that could be written. */
    public long failed() {
        return failed.get();
    }

    /** How many vectors are sent and not yet decided. */
    public int inFlight() {
        return stream.inFlight();
    }

    /** Sends no more. Vectors already sent still land; what was taken and not sent comes round again. */
    @Override
    public void close() {
        stream.close();
        settle();
    }
}
