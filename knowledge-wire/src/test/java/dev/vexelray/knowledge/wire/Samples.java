package dev.vexelray.knowledge.wire;

import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.Json;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.query.AuditRecord;
import dev.vexelray.knowledge.api.query.Plan;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.EmbeddingState;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;

import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** One instance of every wire record, each field set to something other than its default, and the engine values. */
final class Samples {

    private Samples() {
    }

    static final Timestamp TS = new Timestamp(1_765_000_000_000_000L, 7);
    static final Id ID = Id.of(1_765_000_000_000L, 42, 3, 9);
    static final Id ID2 = Id.of(1_765_000_000_001L, 42, 3, 10);

    /** Every scalar and array type, with a value each. */
    static final List<ColumnType> ALL_TYPES = List.of(ColumnType.values());

    static Object value(ColumnType t) {
        return switch (t) {
            case BOOL -> true;
            case INT4 -> -7;
            case INT8 -> 1L << 40;
            case FLOAT8 -> -0.5;
            case TEXT -> "héllo 𝄞";
            case BYTES -> new byte[]{0, -1, 7};
            case UUID -> new UUID(1, -2);
            case TIMESTAMP -> Instant.ofEpochSecond(1_765_000_000L, 123_000);
            case ID -> ID;
            case DECIMAL -> new BigDecimal("-12.340");
            case JSON -> Json.parse("{\"a\":[1,true,null]}");
            default -> Arrays.asList(value(t.elementType()), null);
        };
    }

    static final Row ROW = Row.of(ALL_TYPES.stream().map(Samples::value).toList());

    static final TableDef CLUB = TableDef.builder("club").column("name", ColumnType.TEXT).notNull().build();

    static final TableDef MEMBER = new TableDef("member",
            List.of(new dev.vexelray.knowledge.api.ColumnDef("name", ColumnType.TEXT, true),
                    new dev.vexelray.knowledge.api.ColumnDef("age", ColumnType.INT4, false),
                    new dev.vexelray.knowledge.api.ColumnDef("club", ColumnType.ID, true),
                    new dev.vexelray.knowledge.api.ColumnDef("tags", ColumnType.TEXT_ARRAY, false)),
            List.of(new IndexDef("member_name", List.of("name", "age"), true)),
            List.of(new dev.vexelray.knowledge.api.RefDef("club", "club", DeleteRule.CASCADE)),
            List.of(new CheckDef("grown", "age >= 18")), "club", null, null);

    static final TableDef FOLLOWS = TableDef.builder("follows")
            .column("from", ColumnType.ID).notNull().references("member", DeleteRule.CASCADE).source()
            .column("to", ColumnType.ID).notNull().references("member", DeleteRule.CASCADE).target().build();

    static final GraphDef GRAPH = new GraphDef("social", List.of("member", "club"),
            List.of(GraphDef.Label.edge("follows"), GraphDef.Label.reference("member", "club").as("in")));

    static final EmbeddingDef SPACE = new EmbeddingDef("bio@v1", List.of("member"), List.of("name"),
            ElementType.FLOAT16, 8, true, List.of(EmbeddingDef.Hnsw.of(ScoreMode.COSINE, 12, 100)), 0.75,
            EmbeddingState.ACTIVE);

    static final List<Ddl> DDLS = List.of(Ddl.createTable(CLUB), Ddl.dropTable("club"),
            Ddl.addColumn("member", "nick", ColumnType.TEXT), Ddl.addIndex("member", new IndexDef("by_age",
                    List.of("age"), false)), Ddl.addCheck("member", new CheckDef("old", "age < 200")),
            Ddl.createGraph(GRAPH), Ddl.dropGraph("social"), Ddl.createEmbedding(SPACE), Ddl.dropEmbedding("bio@v1"),
            Ddl.setEmbeddingState("bio@v1", EmbeddingState.DEFAULT));

    static final List<ColumnType> INDEX = List.of(ColumnType.TEXT, ColumnType.INT4);

    static final List<KeyRange> RANGES = List.of(KeyRange.all(), KeyRange.equal("ada"), KeyRange.equal("ada", null),
            KeyRange.between(List.of("a"), List.of("b", 3)), KeyRange.range(List.of("a"), false, null, true),
            KeyRange.range(null, true, List.of("z", 9), false), KeyRange.prefix("ad"));

    static final List<Outcome> OUTCOMES = List.of(new Outcome.Committed(TS),
            new Outcome.Conflict(List.of("member " + ID), TS), new Outcome.DeadlineExceeded(),
            new Outcome.ConstraintViolated("unique member_name"),
            new Outcome.Duplicate(new Outcome.Conflict(List.of("x"), TS)),
            new Outcome.Claimed(List.of("member " + ID), TS));

    static final Plan PLAN = new Plan("Filter", "age > 3", 12, List.of(new Plan("Scan", "member", 40, List.of())));

    static final AuditRecord AUDIT = new AuditRecord("from member", TS, PLAN, List.of("member_name"),
            List.of(new AuditRecord.OperatorStats("Scan", 40, 1_000)), 3, 5_000, 2, List.of("bio@v1"));

    static final List<Vec> VECS = List.of(Vec.float32(1, -2.5f, 3), Vec.float16Rounded(0.5f, 1), Vec.int8(0.25f,
            (byte) -3, (byte) 4));

    // ---- one of each record -------------------------------------------------------------------------------------

    static RowBytes rowBytes() {
        return Specs.row(ALL_TYPES, ROW);
    }

    static byte[] id() {
        return Specs.id(ID);
    }

    static final byte[] KEY = {1, 2, 3, 4};
    static final byte[] IR = {9, 8, 7};

    /** An instance of every record that crosses the link, up then down. */
    static List<Record> messages() {
        Stamp s = Specs.stamp(TS);
        return List.of(
                new Begin(1, 500, 2, "SNAPSHOT", s, s, true, true, List.of(new ClaimSpec("rows", "member", List.of(id())),
                        new ClaimSpec("table", "club", List.of())), "bio@v1"),
                new Get(1, 500, 2, "member", id()),
                new Scan(1, 500, 2, 3, 1000, "member"),
                new ScanIndex(1, 500, 2, 3, 1000, "member_name", Specs.range(RANGES.get(3), INDEX)),
                new ScanUnder(1, 500, 2, 3, 1000, "member", id()),
                new Insert(1, 500, 2, "member", id(), rowBytes()),
                new Update(1, 500, 2, "member", id(), rowBytes()),
                new Delete(1, 500, 2, "member", id()),
                new Embed(1, 500, 2, "member", id(), "bio@v1", Specs.vec(VECS.get(2)), "a bio"),
                new Unembed(1, 500, 2, "member", id(), "bio@v1"),
                new Vector(1, 500, 2, "member", id(), "bio@v1"),
                new SpaceAt(1, 500, 2, "bio"),
                new Query(1, 500, 2, 3, 1000, IR),
                new Explain(1, 500, 2, IR),
                new NextPage(1, 500, 3, 1000),
                new CloseCursor(1, 500, 3),
                new Commit(1, 500, 2, KEY, s, true),
                new Abandon(1, 500, 2),
                Specs.alter(1, 500, DDLS.get(3)),
                Specs.register(1, 500, new dev.vexelray.knowledge.api.Definitions(List.of(CLUB, MEMBER, FOLLOWS),
                        List.of(GRAPH), List.of(SPACE))),
                new Describe(1, 500, "table", "member"),
                new Ids(1, 500, "member", 256),
                new Subscribe(1, 500, 4, List.of("member"), s, true),
                new Unsubscribe(1, 500, 4),
                new Stream(1, 500, KEY, s, List.of(new WriteSpec("member", id(), rowBytes(), null),
                        new WriteSpec("member", Specs.id(ID2), null, null),
                        new WriteSpec("member", id(), null, new VectorSpec("bio@v1", Specs.vec(VECS.get(0)), "a bio", -7)))),
                new Reparent(1, 500, 2, id(), Specs.id(ID2)),
                new Snapshot(1, 500, 2),
                new Settle(1, 500, KEY),
                new Hello(1, 500, "SCRAM-SHA-256", "n,,n=ada,r=rOprNGfwEbeRWgbNEkqO", KEY),
                new Proof(1, 500, "c=biws,r=rOprNGfwEbeRWgbNEkqOxyz,p=AAAA"),
                new Secure(1, 500, "createRole", null, null, new RoleSpec("ada", true, false, List.of("ADMIN"), 10, 2),
                        new GrantSpec("ada", "item", "name", "SELECT"),
                        new PolicySpec("item", "own", "SELECT", "owner = session_role()", null, List.of("ada")), true,
                        3_600_000_000L, new VerifierSpec(new byte[]{1, 2}, 4096, new byte[32], new byte[32])),
                new Inspect(1, 500, "grants", "ada"),
                new ReadAudit(1, 500, new Stamp(0, 0), new Stamp(Long.MAX_VALUE, Integer.MAX_VALUE)),
                new Priorities(1, 500),
                new EndPriority(1, 500, 7),
                new TakeWork(1, 500, "bio@v1", 32),
                new AskCoverage(1, 500, "bio@v1"),
                new AskReplicas(1, 500),
                new Received(9, 500, 7, List.of(8L, 12L)),
                new Leave(1, 500),
                new HandOver(1, 500, 3),
                new Challenge(1, "r=rOprNGfwEbeRWgbNEkqOxyz,s=AAAA,i=4096"),
                new Welcome(1, "ada", "v=AAAA", KEY, true),
                new Done(1),
                new Began(1, s),
                new Got(1, rowBytes()),
                new Inserted(1, id()),
                new Page(1, 3, List.of(rowBytes()), List.of(id()), true, List.of("a"), Specs.types(ALL_TYPES),
                        List.of(Specs.id(ID2)), List.of(rowBytes()), Specs.audit(AUDIT)),
                new Planned(1, Specs.plan(PLAN)),
                new VectorFound(1, Specs.vec(VECS.get(0)), "a bio", true),
                new Ended(1, Specs.outcome(OUTCOMES.get(4))),
                new Described(1, Specs.table(MEMBER), Specs.graph(GRAPH), Specs.space(SPACE)),
                new IdBlock(1, "member", List.of(id(), Specs.id(ID2))),
                new Streamed(1, KEY, Specs.outcome(OUTCOMES.get(1))),
                new Refused(1, "write refused", "claimed", Specs.outcome(OUTCOMES.get(5))),
                new Changes(5, 4, s, List.of(new ChangeSpec("member", id(), rowBytes()),
                        new ChangeSpec("member", Specs.id(ID2), null))),
                new Watermark(6, 4, s),
                new FeedLost(7, 4, s),
                new Inspected(1, List.of(new RoleSpec("ada", true, false, List.of(), 0, 0)), List.of("staff"),
                        List.of(new GrantSpec("ada", "item", null, "SELECT")), List.of(), true,
                        List.of(new TokenSpec("00112233445566ff", "ada", 1, 2))),
                new Audited(1, List.of(new SecurityEventSpec(new Stamp(1_000, 2), "ada", null, "login", "SCRAM-SHA-256"),
                        new SecurityEventSpec(new Stamp(1_001, 0), "bob", "10.0.0.1", "change", "drop role eve"))),
                new PriorityList(1, List.of(new PrioritySpec(7, "ada", s, s, 3, 400, true)), true),
                new WorkList(1, List.of(Specs.work(new dev.vexelray.knowledge.api.vector.EmbedWork("member", ID, ROW, -7),
                        ALL_TYPES))),
                new CoverageFound(1, "bio@v1", s, s, 3, true),
                new ReplicaList(1, List.of(new ReplicaSpec(1, true, 4, 900, 0, 0, false),
                        new ReplicaSpec(2, false, 4, 7, 893, 120, true)), 2),
                new PeerHello(1, 5, -6, 2, new byte[]{1, 2, 3}),
                new PeerChallenge(2, 5, -6, 1, new byte[]{4, 5}, new byte[]{6}),
                new PeerProof(3, new byte[]{7, 8}),
                new PeerAskVote(4, 1, 2, 9, true, 100, 8),
                new PeerVoted(5, 2, 1, 9, true, true),
                new PeerAppend(6, 1, 2, 9, 100, 8, 99, List.of(new PeerEntry(9, 1, new byte[]{1}),
                        new PeerEntry(9, 2, new byte[0]))),
                new PeerAppended(7, 2, 1, 9, true, 100, 102),
                new PeerStandNow(8, 1, 2, 9),
                new PeerOffer(9, 1, 2, 77, 90, 8, 1_000, 2, List.of(10L, 4_000_000_000L)),
                new PeerAskPiece(10, 2, 1, 77, 1, 1 << 20),
                new PeerPiece(11, 1, 2, 77, 1, 1 << 20, new byte[]{9, 9}),
                new PeerPing(12, 123_456),
                new PeerPong(13, 123_456, 1_000_000, 400, 0));
    }

    /** Whether two values are the same, field by field, arrays by content: records compare arrays by identity. */
    static boolean same(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        if (a instanceof byte[] x && b instanceof byte[] y) {
            return Arrays.equals(x, y);
        }
        if (a instanceof List<?> x && b instanceof List<?> y) {
            if (x.size() != y.size()) {
                return false;
            }
            for (int i = 0; i < x.size(); i++) {
                if (!same(x.get(i), y.get(i))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof Map<?, ?> x && b instanceof Map<?, ?> y) {
            return x.equals(y);
        }
        if (a instanceof Record && a.getClass() == b.getClass()) {
            try {
                for (RecordComponent c : a.getClass().getRecordComponents()) {
                    if (!same(c.getAccessor().invoke(a), c.getAccessor().invoke(b))) {
                        return false;
                    }
                }
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
            return true;
        }
        return a.equals(b);
    }
}
