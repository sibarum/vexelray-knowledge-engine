package dev.vexelray.knowledge.wire;

import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.ColumnDef;
import dev.vexelray.knowledge.api.Claim;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.CommitOptions;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.Definitions;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EdgeDef;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.Isolation;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.TxnOptions;
import dev.vexelray.knowledge.api.WriteRefused;
import dev.vexelray.knowledge.api.query.AuditRecord;
import dev.vexelray.knowledge.api.query.Plan;
import dev.vexelray.knowledge.api.query.QueryResult;
import dev.vexelray.knowledge.api.query.QueryTooLarge;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.Write;
import dev.vexelray.knowledge.api.vector.CoverageInfo;
import dev.vexelray.knowledge.api.vector.EmbedWork;
import dev.vexelray.knowledge.api.vector.Embedded;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.encoding.IdCodec;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.expr.IrCodec;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The engine's values to the wire's records and back. Each pair round-trips: {@code x(spec(v))} equals {@code v}.
 *
 * <p>What comes off a link is not trusted. Decoding a malformed record throws {@link IllegalArgumentException} or the
 * encoding's {@code MalformedException}, both unchecked; the server answers either with {@link Refused}. A row decodes
 * by the types it carries, and the server checks those against the catalog's before using it.
 */
public final class Specs {

    private Specs() {
    }

    // ---- timestamps, IDs, rows, vectors -------------------------------------------------------------------------

    /** The timestamp, or null for null. */
    public static Stamp stamp(Timestamp t) {
        return t == null ? null : new Stamp(t.wallMicros(), t.logical());
    }

    /** The timestamp, or null for null. */
    public static Timestamp timestamp(Stamp s) {
        return s == null ? null : new Timestamp(s.wallMicros(), s.logical());
    }

    /** The ID's 12 bytes, or null for null. */
    public static byte[] id(Id id) {
        return id == null ? null : IdCodec.toBytes(id);
    }

    /** The ID of 12 bytes, or null for null. */
    public static Id id(byte[] bytes) {
        return bytes == null ? null : IdCodec.fromBytes(bytes);
    }

    /** Each ID's 12 bytes. */
    public static List<byte[]> ids(List<Id> ids) {
        return ids.stream().map(IdCodec::toBytes).toList();
    }

    /** The IDs. */
    public static List<Id> idsOf(List<byte[]> ids) {
        return ids.stream().map(IdCodec::fromBytes).toList();
    }

    /** The row in the row codec, as columns of {@code types}, carrying the types; null for null. */
    public static RowBytes row(List<ColumnType> types, Row row) {
        return row == null ? null : new RowBytes(types(types), RowCodec.encode(types, row));
    }

    /** The row, decoded by the types it carries; null for null. */
    public static Row row(RowBytes row) {
        return row == null ? null : RowCodec.decode(types(row.types()), row.row());
    }

    /** One code a byte. */
    public static byte[] types(List<ColumnType> types) {
        byte[] out = new byte[types.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) types.get(i).code();
        }
        return out;
    }

    /** The types of the codes, one a byte. */
    public static List<ColumnType> types(byte[] codes) {
        List<ColumnType> out = new ArrayList<>(codes.length);
        for (byte b : codes) {
            out.add(ColumnType.ofCode(b & 0xFF));
        }
        return out;
    }

    /** The vector, or null for null. */
    public static VecSpec vec(Vec v) {
        return v == null ? null : new VecSpec(v.type().code(), v.dims(), v.encoded());
    }

    /** The vector, or null for null. */
    public static Vec vec(VecSpec v) {
        return v == null ? null : Vec.decode(ElementType.ofCode(v.type()), v.dims(), v.bytes());
    }

    /** A row's vector, or nothing: what {@link VectorFound} carries. */
    public static VectorFound vectorFound(long id, Optional<Embedded> e) {
        return e.map(x -> new VectorFound(id, vec(x.vec()), x.instruction(), x.stale()))
                .orElseGet(() -> new VectorFound(id, null, null, false));
    }

    /** The vector {@link VectorFound} carries, if it carries one. */
    public static Optional<Embedded> embedded(VectorFound f) {
        return f.vec() == null ? Optional.empty() : Optional.of(new Embedded(vec(f.vec()), f.instruction(), f.stale()));
    }

    // ---- definitions --------------------------------------------------------------------------------------------

    public static TableSpec table(TableDef t) {
        if (t == null) {
            return null;
        }
        return new TableSpec(t.name(),
                t.columns().stream().map(c -> new ColumnSpec(c.name(), c.type().code(), c.notNull())).toList(),
                t.indexes().stream().map(Specs::index).toList(),
                t.references().stream().map(r -> new RefSpec(r.column(), r.target(), r.onDelete().code())).toList(),
                t.checks().stream().map(Specs::check).toList(),
                t.parent(), t.extensionOf(), t.edge() == null ? null : t.edge().source(),
                t.edge() == null ? null : t.edge().target());
    }

    public static TableDef table(TableSpec t) {
        if (t == null) {
            return null;
        }
        if ((t.edgeSource() == null) != (t.edgeTarget() == null)) {
            throw new IllegalArgumentException("table " + t.name() + ": an edge has both ends or neither");
        }
        return new TableDef(t.name(),
                t.columns().stream().map(c -> new ColumnDef(c.name(), ColumnType.ofCode(c.type()), c.notNull()))
                        .toList(),
                t.indexes().stream().map(Specs::index).toList(),
                t.references().stream().map(r -> new RefDef(r.column(), r.target(), DeleteRule.ofCode(r.onDelete())))
                        .toList(),
                t.checks().stream().map(Specs::check).toList(),
                t.parent(), t.extensionOf(),
                t.edgeSource() == null ? null : new EdgeDef(t.edgeSource(), t.edgeTarget()));
    }

    public static IndexSpec index(IndexDef i) {
        return i == null ? null : new IndexSpec(i.name(), i.columns(), i.unique());
    }

    public static IndexDef index(IndexSpec i) {
        return i == null ? null : new IndexDef(i.name(), i.columns(), i.unique());
    }

    public static CheckSpec check(CheckDef k) {
        return k == null ? null : new CheckSpec(k.name(), k.expr());
    }

    public static CheckDef check(CheckSpec k) {
        return k == null ? null : new CheckDef(k.name(), k.expr());
    }

    public static GraphSpec graph(GraphDef g) {
        return g == null ? null : new GraphSpec(g.name(), g.nodes(),
                g.labels().stream().map(l -> new LabelSpec(l.name(), l.table(), l.column())).toList());
    }

    public static GraphDef graph(GraphSpec g) {
        return g == null ? null : new GraphDef(g.name(), g.nodes(),
                g.labels().stream().map(l -> new GraphDef.Label(l.name(), l.table(), l.column())).toList());
    }

    public static SpaceSpec space(EmbeddingDef e) {
        if (e == null) {
            return null;
        }
        return new SpaceSpec(e.key(), e.tables(), e.sources(), e.type().code(), e.dims(), e.synchronous(),
                e.indexes().stream().map(v -> new VectorIndexSpec(v.kind(), v.metric().name(), v.params())).toList(),
                e.threshold(), e.state().name());
    }

    public static EmbeddingDef space(SpaceSpec e) {
        if (e == null) {
            return null;
        }
        return new EmbeddingDef(e.key(), e.tables(), e.sources(), ElementType.ofCode(e.type()), e.dims(),
                e.synchronous(), e.indexes().stream().map(v -> new EmbeddingDef.VectorIndex(v.kind(),
                        ScoreMode.valueOf(v.metric()), v.params())).toList(),
                e.threshold(), EmbeddingState.valueOf(e.state()));
    }

    /** Definitions to register, as a request. */
    public static Register register(long id, long within, Definitions d) {
        return new Register(id, within, d.tables().stream().map(Specs::table).toList(),
                d.graphs().stream().map(Specs::graph).toList(), d.embeddings().stream().map(Specs::space).toList());
    }

    /** The definitions a request registers. */
    public static Definitions definitions(Register r) {
        return new Definitions(r.tables().stream().map(Specs::table).toList(),
                r.graphs().stream().map(Specs::graph).toList(), r.spaces().stream().map(Specs::space).toList());
    }

    // ---- schema changes -----------------------------------------------------------------------------------------

    /** A schema change, as a request. */
    public static Alter alter(long id, long within, Ddl ddl) {
        return switch (ddl) {
            case Ddl.CreateTable c -> alter(id, within, "createTable", null, table(c.table()), null, 0, null, null,
                    null, null, null);
            case Ddl.DropTable d -> alter(id, within, "dropTable", d.table(), null, null, 0, null, null, null, null,
                    null);
            case Ddl.AddColumn a -> alter(id, within, "addColumn", a.table(), null, a.column(), a.type().code(), null,
                    null, null, null, null);
            case Ddl.AddIndex a -> alter(id, within, "addIndex", a.table(), null, null, 0, index(a.index()), null,
                    null, null, null);
            case Ddl.AddCheck a -> alter(id, within, "addCheck", a.table(), null, null, 0, null, check(a.check()),
                    null, null, null);
            case Ddl.CreateGraph c -> alter(id, within, "createGraph", null, null, null, 0, null, null,
                    graph(c.graph()), null, null);
            case Ddl.DropGraph d -> alter(id, within, "dropGraph", d.graph(), null, null, 0, null, null, null, null,
                    null);
            case Ddl.CreateEmbedding c -> alter(id, within, "createEmbedding", null, null, null, 0, null, null, null,
                    space(c.embedding()), null);
            case Ddl.DropEmbedding d -> alter(id, within, "dropEmbedding", d.key(), null, null, 0, null, null, null,
                    null, null);
            case Ddl.SetEmbeddingState s -> alter(id, within, "setEmbeddingState", s.key(), null, null, 0, null, null,
                    null, null, s.state().name());
        };
    }

    private static Alter alter(long id, long within, String kind, String name, TableSpec table, String column,
                               int type, IndexSpec index, CheckSpec check, GraphSpec graph, SpaceSpec space,
                               String state) {
        return new Alter(id, within, kind, name, table, column, type, index, check, graph, space, state);
    }

    /** The schema change a request asks for. */
    public static Ddl ddl(Alter a) {
        return switch (a.kind()) {
            case "createTable" -> Ddl.createTable(table(need(a.table(), a)));
            case "dropTable" -> Ddl.dropTable(need(a.name(), a));
            case "addColumn" -> Ddl.addColumn(need(a.name(), a), need(a.column(), a), ColumnType.ofCode(a.type()));
            case "addIndex" -> Ddl.addIndex(need(a.name(), a), index(need(a.index(), a)));
            case "addCheck" -> Ddl.addCheck(need(a.name(), a), check(need(a.check(), a)));
            case "createGraph" -> Ddl.createGraph(graph(need(a.graph(), a)));
            case "dropGraph" -> Ddl.dropGraph(need(a.name(), a));
            case "createEmbedding" -> Ddl.createEmbedding(space(need(a.space(), a)));
            case "dropEmbedding" -> Ddl.dropEmbedding(need(a.name(), a));
            case "setEmbeddingState" -> Ddl.setEmbeddingState(need(a.name(), a),
                    EmbeddingState.valueOf(need(a.state(), a)));
            default -> throw new IllegalArgumentException("no schema change is " + a.kind());
        };
    }

    private static <T> T need(T value, Alter a) {
        if (value == null) {
            throw new IllegalArgumentException("schema change " + a.kind() + " is missing a part");
        }
        return value;
    }

    // ---- transactions -------------------------------------------------------------------------------------------

    /** A begin, as a request, with the client's read-your-writes floor. */
    public static Begin begin(long id, long within, long txn, TxnOptions o, Timestamp floor) {
        return new Begin(id, within, txn, o.isolation().name(), stamp(floor), stamp(o.trustedSnapshot()), o.trusted(),
                o.priority(), o.claims().stream().map(Specs::claim).toList(), o.covering());
    }

    public static ClaimSpec claim(Claim c) {
        return switch (c) {
            case Claim.Rows(String table, List<Id> ids) -> new ClaimSpec("rows", table, ids(ids));
            case Claim.Table(String table) -> new ClaimSpec("table", table, List.of());
            case Claim.Subtree(String table, Id root) -> new ClaimSpec("subtree", table, List.of(id(root)));
        };
    }

    public static Claim claim(ClaimSpec c) {
        return switch (c.kind()) {
            case "rows" -> Claim.rows(c.table(), idsOf(c.ids()));
            case "table" -> Claim.table(c.table());
            case "subtree" -> {
                if (c.ids().size() != 1) {
                    throw new IllegalArgumentException("a subtree has one root, not " + c.ids().size());
                }
                yield Claim.subtree(c.table(), id(c.ids().getFirst()));
            }
            default -> throw new IllegalArgumentException("no claim is " + c.kind());
        };
    }

    /** The options a begin asks for. */
    public static TxnOptions options(Begin b) {
        return new TxnOptions(Isolation.valueOf(b.isolation()), timestamp(b.trustedSnapshot()), b.trusted(),
                b.priority(), b.claims().stream().map(Specs::claim).toList(), b.covering());
    }

    /**
     * A commit, as a request, under {@code key}: the caller's, or one the client made (C-6). None, {@code null},
     * travels as an empty key: a key is never empty.
     */
    public static Commit commit(long id, long within, long txn, CommitOptions o, byte[] key, boolean async) {
        return new Commit(id, within, txn, key == null ? new byte[0] : key, stamp(o.stamp()), async);
    }

    /** The options a commit asks for; an empty key is none. */
    public static CommitOptions options(Commit c) {
        return new CommitOptions(c.key().length == 0 ? null : c.key(), timestamp(c.stamp()));
    }

    /** A key range, its bounds as columns of the index's leading {@code types}. */
    public static RangeSpec range(KeyRange r, List<ColumnType> types) {
        return switch (r) {
            case KeyRange.All a -> new RangeSpec("all", null, false, null, false, null);
            case KeyRange.Equal e -> new RangeSpec("equal", tuple(e.values(), types), true, null, false, null);
            case KeyRange.Between b -> new RangeSpec("between", tuple(b.from(), types), true, tuple(b.to(), types),
                    false, null);
            case KeyRange.Range g -> new RangeSpec("range", tuple(g.from(), types), g.fromInclusive(),
                    tuple(g.to(), types), g.toInclusive(), null);
            case KeyRange.TextPrefix p -> new RangeSpec("prefix", null, false, null, false, p.prefix());
        };
    }

    private static RowBytes tuple(List<?> values, List<ColumnType> types) {
        if (values == null) {
            return null;
        }
        if (values.size() > types.size()) {
            throw new IllegalArgumentException("a bound of " + values.size() + " values over " + types.size()
                    + " columns");
        }
        return row(types.subList(0, values.size()), Row.of(values));
    }

    /** The key range a request scans. */
    public static KeyRange range(RangeSpec r) {
        return switch (r.kind()) {
            case "all" -> KeyRange.all();
            case "equal" -> KeyRange.equal(values(row(bound(r.from(), r))).toArray());
            case "between" -> KeyRange.between(values(row(bound(r.from(), r))), values(row(bound(r.to(), r))));
            case "range" -> KeyRange.range(r.from() == null ? null : values(row(r.from())), r.fromInclusive(),
                    r.to() == null ? null : values(row(r.to())), r.toInclusive());
            case "prefix" -> {
                if (r.prefix() == null) {
                    throw new IllegalArgumentException("a prefix range has no prefix");
                }
                yield KeyRange.prefix(r.prefix());
            }
            default -> throw new IllegalArgumentException("no key range is " + r.kind());
        };
    }

    private static List<Object> values(Row row) {
        List<Object> out = new ArrayList<>(row.size());
        for (int i = 0; i < row.size(); i++) {
            out.add(row.get(i));
        }
        return out;
    }

    private static RowBytes bound(RowBytes b, RangeSpec r) {
        if (b == null) {
            throw new IllegalArgumentException("an " + r.kind() + " range is missing a bound");
        }
        return b;
    }

    // ---- outcomes, plans, results -------------------------------------------------------------------------------

    public static OutcomeSpec outcome(Outcome o) {
        return switch (o) {
            case Outcome.Committed c -> new OutcomeSpec("committed", stamp(c.commitTs()), List.of(), null, null);
            case Outcome.Conflict c -> new OutcomeSpec("conflict", stamp(c.winner()), c.rows(), null, null);
            case Outcome.Claimed c -> new OutcomeSpec("claimed", stamp(c.since()), c.rows(), null, null);
            case Outcome.Stale s -> new OutcomeSpec("stale", null, s.rows(), null, null);
            case Outcome.DeadlineExceeded d -> new OutcomeSpec("deadline", null, List.of(), null, null);
            case Outcome.ConstraintViolated c -> new OutcomeSpec("constraint", null, List.of(), c.constraint(), null);
            case Outcome.Duplicate d -> new OutcomeSpec("duplicate", null, List.of(), null, outcome(d.original()));
        };
    }

    public static Outcome outcome(OutcomeSpec o) {
        return switch (o.kind()) {
            case "committed" -> new Outcome.Committed(timestamp(o.at()));
            case "conflict" -> new Outcome.Conflict(o.rows(), timestamp(o.at()));
            case "claimed" -> new Outcome.Claimed(o.rows(), timestamp(o.at()));
            case "stale" -> new Outcome.Stale(o.rows());
            case "deadline" -> new Outcome.DeadlineExceeded();
            case "constraint" -> new Outcome.ConstraintViolated(o.constraint());
            case "duplicate" -> {
                if (o.original() == null) {
                    throw new IllegalArgumentException("a duplicate without its original");
                }
                yield new Outcome.Duplicate(outcome(o.original()));
            }
            default -> throw new IllegalArgumentException("no outcome is " + o.kind());
        };
    }

    public static PlanSpec plan(Plan p) {
        return p == null ? null : new PlanSpec(p.operator(), p.detail(), p.cost(),
                p.inputs().stream().map(Specs::plan).toList());
    }

    public static Plan plan(PlanSpec p) {
        return p == null ? null : new Plan(p.operator(), p.detail(), p.cost(),
                p.inputs().stream().map(Specs::plan).toList());
    }

    public static AuditSpec audit(AuditRecord a) {
        return a == null ? null : new AuditSpec(a.query(), stamp(a.snapshot()), plan(a.plan()), a.indexes(),
                a.operators().stream().map(o -> new OperatorSpec(o.operator(), o.rows(), o.nanos())).toList(),
                a.rows(), a.nanos(), a.adjacencyReads(), a.vectors());
    }

    public static AuditRecord audit(AuditSpec a) {
        return a == null ? null : new AuditRecord(a.query(), timestamp(a.snapshot()), plan(a.plan()), a.indexes(),
                a.operators().stream().map(o -> new AuditRecord.OperatorStats(o.operator(), o.rows(), o.nanos()))
                        .toList(), a.rows(), a.nanos(), a.adjacencyReads(), a.vectors());
    }

    // ---- refusals ----------------------------------------------------------------------------------------------

    /** A refusal's kind for a query whose result is over its limit; {@link QueryTooLarge} at the client. */
    public static final String TOO_LARGE = "too large";

    /**
     * A refusal's kind for a {@link Settle} whose key had nothing decided under it: the commit was not applied, and now
     * never will be (C-6).
     */
    public static final String NOT_APPLIED = "not applied";

    /** A refusal's kind for any other failure; an {@link EngineException} at the client. */
    public static final String REFUSED = "refused";

    /** {@link Refused}'s kind for a request refused for want of a privilege (M6): {@code AccessDenied}. */
    public static final String DENIED = "denied";

    /** {@link Refused}'s kind for a write or claims refused by a claim or a conflict (slice 6): {@code WriteRefused}. */
    public static final String WRITE_REFUSED = "write refused";

    /** {@link Refused}'s kind from a replica that does not lead, or leads no more (slice 7): {@code NotLeader}. */
    public static final String NOT_LEADER = "not leader";

    /** The same, of a commit that may yet be committed: {@code NotLeader.inDoubt}. */
    public static final String IN_DOUBT = "in doubt";

    /** The refusal of request {@code id}, which failed with {@code e}: its kind and its text. */
    public static Refused refused(long id, Throwable e) {
        String message = e.getMessage() == null ? e.toString() : e.getMessage();
        if (e instanceof WriteRefused w) {
            return new Refused(id, WRITE_REFUSED, message, outcome(w.outcome()));
        }
        if (e instanceof dev.vexelray.knowledge.api.NotLeader n) {
            return new Refused(id, n.inDoubt() ? IN_DOUBT : NOT_LEADER, message, null);
        }
        return new Refused(id, e instanceof QueryTooLarge ? TOO_LARGE
                : e instanceof dev.vexelray.knowledge.api.security.AccessDenied ? DENIED : REFUSED, message, null);
    }

    /** What a refusal is at the client: the exception the engine in process would have thrown. */
    public static EngineException exception(Refused r) {
        return switch (r.kind()) {
            case TOO_LARGE -> new QueryTooLarge(r.message());
            case DENIED -> new dev.vexelray.knowledge.api.security.AccessDenied(r.message());
            case WRITE_REFUSED -> r.outcome() == null ? new EngineException(r.message())
                    : new WriteRefused(outcome(r.outcome()));
            case NOT_LEADER -> new dev.vexelray.knowledge.api.NotLeader(r.message(), false);
            case IN_DOUBT -> new dev.vexelray.knowledge.api.NotLeader(r.message(), true);
            case NOT_APPLIED -> new dev.vexelray.knowledge.api.SessionLost(r.message());
            default -> new EngineException(r.message());
        };
    }

    /**
     * One write of a micro-commit. {@code types} are its table's columns', by its name; asked for only when it writes a row.
     */
    public static WriteSpec write(Write w, java.util.function.Function<String, List<ColumnType>> types) {
        Write.Vector v = w.vector();
        return new WriteSpec(w.table(), id(w.id()), w.row() == null ? null : row(types.apply(w.table()), w.row()),
                v == null ? null : new VectorSpec(v.space(), vec(v.vec()), v.instruction(), v.token()));
    }

    /** The vector a micro-commit's write carries, or null. */
    public static Write.Vector vector(VectorSpec v) {
        return v == null ? null : new Write.Vector(v.space(), vec(v.vec()), v.instruction(), v.token());
    }

    /** An entity to embed, its sources of these {@code types}. */
    public static WorkSpec work(EmbedWork w, List<ColumnType> types) {
        return new WorkSpec(w.table(), id(w.id()), row(types, w.sources()), w.token());
    }

    public static EmbedWork work(WorkSpec w) {
        return new EmbedWork(w.table(), id(w.rowId()), row(w.sources()), w.token());
    }

    public static CoverageFound coverage(long id, CoverageInfo c) {
        return new CoverageFound(id, c.space(), stamp(c.covered()), stamp(c.position()), c.pending(), c.scanning());
    }

    public static CoverageInfo coverage(CoverageFound c) {
        return new CoverageInfo(c.space(), timestamp(c.covered()), timestamp(c.position()), c.pending(), c.scanning());
    }

    /** The query's IR, in its own codec. */
    public static byte[] ir(Rel query) {
        return IrCodec.encode(query);
    }

    /** The query an IR encodes. */
    public static Rel ir(byte[] bytes) {
        return IrCodec.decodeRel(bytes);
    }

    /**
     * A query's result as the pages of cursor {@code cursor}, each of at most {@code rows} rows and stopping once past
     * {@link Wire#PAGE_BYTES} (G4): the first carries the columns and types, the last the rows fetched and the audit.
     * Its rows are encoded by the declared output types; each fetched row by {@code fetchedTypes} of its ID's table.
     */
    public static List<Page> pages(long id, long cursor, QueryResult r, int rows,
                                   java.util.function.Function<Id, List<ColumnType>> fetchedTypes) {
        List<Page> out = new ArrayList<>();
        int at = 0;
        do {
            Wire.PageFill fill = new Wire.PageFill(rows);
            List<RowBytes> page = new ArrayList<>();
            List<byte[]> ids = new ArrayList<>();
            while (at < r.rows().size() && !fill.full()) {
                RowBytes row = row(r.types(), r.rows().get(at));
                byte[] rowId = r.ids().isEmpty() ? new byte[0] : id(r.ids().get(at));
                page.add(row);
                ids.add(rowId);
                fill.add(row, rowId);
                at++;
            }
            boolean first = out.isEmpty();
            boolean last = at >= r.rows().size();
            List<byte[]> fetchedIds = new ArrayList<>();
            List<RowBytes> fetchedRows = new ArrayList<>();
            if (last) {
                for (Map.Entry<Id, Row> e : r.fetched().entrySet()) {
                    fetchedIds.add(id(e.getKey()));
                    fetchedRows.add(row(fetchedTypes.apply(e.getKey()), e.getValue()));
                }
            }
            out.add(new Page(id, cursor, page, ids, last, first ? r.columns() : List.of(),
                    first ? types(r.types()) : null, fetchedIds, fetchedRows, last ? audit(r.audit()) : null));
        } while (at < r.rows().size());
        return out;
    }

    /** The query result the pages of one cursor make, in order. */
    public static QueryResult result(List<Page> pages) {
        if (pages.isEmpty() || pages.getFirst().types() == null) {
            throw new IllegalArgumentException("a query's first page carries its columns and types");
        }
        Page first = pages.getFirst();
        List<Row> rows = new ArrayList<>();
        List<Id> ids = new ArrayList<>();
        Map<Id, Row> fetched = new LinkedHashMap<>();
        AuditRecord audit = null;
        for (Page p : pages) {
            p.rows().forEach(x -> rows.add(row(x)));
            for (byte[] i : p.ids()) {
                if (i.length > 0) {
                    ids.add(id(i));
                }
            }
            for (int k = 0; k < p.fetchedIds().size(); k++) {
                fetched.put(id(p.fetchedIds().get(k)), row(p.fetchedRows().get(k)));
            }
            if (p.audit() != null) {
                audit = audit(p.audit());
            }
        }
        return new QueryResult(first.columns(), types(first.types()), rows, ids, fetched, audit);
    }
}
