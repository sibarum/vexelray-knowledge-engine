package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.RowCodec;
import dev.vexelray.knowledge.encoding.Varint;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The binary form of the plan IR (slice 2 plan §7.8): how a stored check constraint, and later a query on the wire,
 * is written. A format byte, {@value #FORMAT}, then the tree in prefix order:
 *
 * <pre>
 * node      a tag byte, then its parts in declaration order
 * text      a varint length, UTF-8
 * list      a varint count, the items
 * enum      a byte (each constant's code is permanent, below)
 * literal   the type code, then a varint length and the value as a one-column row ({@link RowCodec})
 * vector    the element type's code, a varint dimension count, then a varint length and its stored encoding
 * </pre>
 *
 * Every tag and enum code here is permanent: a new node or constant takes a new code. Reading checks everything the
 * IR's constructors check, and refuses trees deeper than {@value #MAX_DEPTH}.
 */
public final class IrCodec {

    /** The format this codec writes and reads. */
    public static final int FORMAT = 1;

    /** How deeply a tree may nest. */
    public static final int MAX_DEPTH = 1000;

    // expression tags
    private static final int COL = 1;
    private static final int LIT = 2;
    private static final int CMP = 3;
    private static final int AND = 4;
    private static final int OR = 5;
    private static final int NOT = 6;
    private static final int IS_NULL = 7;
    private static final int ARITH = 8;
    private static final int NEG = 9;
    private static final int CAST = 10;
    private static final int STARTS_WITH = 11;
    private static final int IN = 12;
    private static final int JSON_PATH = 13;
    private static final int SIMILARITY = 14;
    private static final int FIELD = 1;
    private static final int INDEX = 2;

    // relation tags
    private static final int SCAN = 32;
    private static final int UNDER = 33;
    private static final int WITH = 34;
    private static final int WITHOUT = 35;
    private static final int FILTER = 36;
    private static final int PROJECT = 37;
    private static final int JOIN = 38;
    private static final int FOLLOW = 39;
    private static final int GROUP = 40;
    private static final int SORT = 41;
    private static final int LIMIT = 42;
    private static final int FETCH = 43;
    private static final int EXPAND = 44;
    private static final int REACH = 45;
    private static final int DISTINCT = 46;
    private static final int NEAREST = 47;

    private static final Expr.CmpOp[] CMP_OPS = {Expr.CmpOp.EQ, Expr.CmpOp.NE, Expr.CmpOp.LT, Expr.CmpOp.LE,
            Expr.CmpOp.GT, Expr.CmpOp.GE};
    private static final Expr.ArithOp[] ARITH_OPS = {Expr.ArithOp.ADD, Expr.ArithOp.SUB, Expr.ArithOp.MUL,
            Expr.ArithOp.DIV, Expr.ArithOp.MOD};
    private static final Rel.JoinKind[] JOIN_KINDS = {Rel.JoinKind.INNER, Rel.JoinKind.LEFT};
    private static final Rel.Direction[] DIRECTIONS = {Rel.Direction.OUT, Rel.Direction.IN, Rel.Direction.BOTH};
    private static final ScoreMode[] SCORE_MODES = {ScoreMode.DOT, ScoreMode.COSINE, ScoreMode.L2, ScoreMode.L2_UNIT};
    private static final Rel.AggFn[] AGG_FNS = {Rel.AggFn.COUNT, Rel.AggFn.SUM, Rel.AggFn.MIN, Rel.AggFn.MAX,
            Rel.AggFn.AVG};

    private IrCodec() {
    }

    public static byte[] encode(Expr e) {
        ByteWriter out = new ByteWriter();
        out.writeByte(FORMAT);
        expr(out, e);
        return out.toByteArray();
    }

    public static byte[] encode(Rel r) {
        ByteWriter out = new ByteWriter();
        out.writeByte(FORMAT);
        rel(out, r);
        return out.toByteArray();
    }

    /**
     * Reads an expression.
     *
     * @throws MalformedException if the bytes are not one
     */
    public static Expr decodeExpr(byte[] bytes) {
        ByteReader in = start(bytes);
        Expr e = guarded(() -> expr(in, 0));
        end(in);
        return e;
    }

    /**
     * Reads a relation.
     *
     * @throws MalformedException if the bytes are not one
     */
    public static Rel decodeRel(byte[] bytes) {
        ByteReader in = start(bytes);
        Rel r = guarded(() -> rel(in, 0));
        end(in);
        return r;
    }

    private interface Read<T> {
        T read();
    }

    private static <T> T guarded(Read<T> read) {
        try {
            return read.read();
        } catch (IllegalArgumentException | ExprException e) {
            throw new MalformedException("bad plan IR: " + e.getMessage());
        }
    }

    private static ByteReader start(byte[] bytes) {
        ByteReader in = new ByteReader(bytes);
        int format = in.readByte();
        if (format != FORMAT) {
            throw new MalformedException("plan IR format " + format);
        }
        return in;
    }

    private static void end(ByteReader in) {
        if (in.hasRemaining()) {
            throw new MalformedException(in.remaining() + " bytes after the plan IR");
        }
    }

    // ---------------------------------------------------------------- writing

    private static void expr(ByteWriter out, Expr e) {
        switch (e) {
            case Expr.Col c -> {
                out.writeByte(COL);
                text(out, c.source());
                text(out, c.column());
            }
            case Expr.Lit l -> {
                out.writeByte(LIT);
                out.writeByte(l.type().code());
                byte[] row = RowCodec.encode(List.of(l.type()), Row.of(new Object[] {l.value()}));
                Varint.write(out, row.length);
                out.writeBytes(row);
            }
            case Expr.Cmp c -> {
                out.writeByte(CMP);
                out.writeByte(code(CMP_OPS, c.op()));
                expr(out, c.left());
                expr(out, c.right());
            }
            case Expr.And a -> exprs(out.writeByte(AND), a.operands());
            case Expr.Or o -> exprs(out.writeByte(OR), o.operands());
            case Expr.Not n -> expr(out.writeByte(NOT), n.operand());
            case Expr.IsNull n -> expr(out.writeByte(IS_NULL), n.operand());
            case Expr.Arith a -> {
                out.writeByte(ARITH);
                out.writeByte(code(ARITH_OPS, a.op()));
                expr(out, a.left());
                expr(out, a.right());
            }
            case Expr.Neg n -> expr(out.writeByte(NEG), n.operand());
            case Expr.Cast c -> {
                expr(out.writeByte(CAST), c.operand());
                out.writeByte(c.type().code());
            }
            case Expr.StartsWith s -> {
                expr(out.writeByte(STARTS_WITH), s.text());
                expr(out, s.prefix());
            }
            case Expr.In in -> {
                expr(out.writeByte(IN), in.value());
                exprs(out, in.options());
            }
            case Expr.Similarity s -> {
                out.writeByte(SIMILARITY);
                out.writeByte(code(SCORE_MODES, s.mode()));
                text(out, s.space());
                text(out, s.source());
                vec(out, s.query());
            }
            case Expr.JsonPath p -> {
                expr(out.writeByte(JSON_PATH), p.json());
                Varint.write(out, p.path().size());
                for (Expr.Step s : p.path()) {
                    switch (s) {
                        case Expr.Field f -> text(out.writeByte(FIELD), f.name());
                        case Expr.Index i -> Varint.write(out.writeByte(INDEX), i.index());
                    }
                }
                out.writeByte(p.as().code());
            }
        }
    }

    private static void exprs(ByteWriter out, List<Expr> es) {
        Varint.write(out, es.size());
        for (Expr e : es) {
            expr(out, e);
        }
    }

    private static void rel(ByteWriter out, Rel r) {
        switch (r) {
            case Rel.Scan s -> {
                text(out.writeByte(SCAN), s.type());
                text(out, s.as());
            }
            case Rel.Under u -> {
                text(out.writeByte(UNDER), u.type());
                text(out, u.as());
                expr(out, u.ancestor());
            }
            case Rel.With w -> {
                rel(out.writeByte(WITH), w.input());
                text(out, w.source());
                text(out, w.extension());
                text(out, w.as());
            }
            case Rel.Without w -> {
                rel(out.writeByte(WITHOUT), w.input());
                text(out, w.source());
                text(out, w.extension());
            }
            case Rel.Filter f -> {
                rel(out.writeByte(FILTER), f.input());
                expr(out, f.predicate());
            }
            case Rel.Project p -> {
                rel(out.writeByte(PROJECT), p.input());
                named(out, p.outputs());
                text(out, p.as());
            }
            case Rel.Join j -> {
                out.writeByte(JOIN);
                out.writeByte(code(JOIN_KINDS, j.kind()));
                rel(out, j.left());
                rel(out, j.right());
                expr(out, j.on());
            }
            case Rel.Follow f -> {
                rel(out.writeByte(FOLLOW), f.input());
                text(out, f.source());
                text(out, f.reference());
                text(out, f.as());
                out.writeByte(code(JOIN_KINDS, f.kind()));
            }
            case Rel.GroupBy g -> {
                rel(out.writeByte(GROUP), g.input());
                named(out, g.keys());
                Varint.write(out, g.aggregates().size());
                for (Rel.Agg a : g.aggregates()) {
                    text(out, a.name());
                    out.writeByte(code(AGG_FNS, a.fn()));
                    out.writeByte(a.arg() == null ? 0 : 1);
                    if (a.arg() != null) {
                        expr(out, a.arg());
                    }
                }
                text(out, g.as());
            }
            case Rel.Sort s -> {
                rel(out.writeByte(SORT), s.input());
                Varint.write(out, s.keys().size());
                for (Rel.SortKey k : s.keys()) {
                    expr(out, k.expr());
                    out.writeByte(k.descending() ? 1 : 0);
                }
            }
            case Rel.Limit l -> {
                rel(out.writeByte(LIMIT), l.input());
                Varint.write(out, l.count());
                Varint.write(out, l.offset());
            }
            case Rel.Expand x -> {
                rel(out.writeByte(EXPAND), x.input());
                text(out, x.source());
                text(out, x.graph());
                labels(out, x.labels());
                out.writeByte(code(DIRECTIONS, x.direction()));
                optional(out, x.edgeAs());
                text(out, x.nodeAs());
                out.writeByte(code(JOIN_KINDS, x.kind()));
            }
            case Rel.Reach x -> {
                rel(out.writeByte(REACH), x.input());
                text(out, x.source());
                text(out, x.graph());
                labels(out, x.labels());
                out.writeByte(code(DIRECTIONS, x.direction()));
                Varint.write(out, x.min());
                Varint.write(out, x.max());
                text(out, x.nodeAs());
                optional(out, x.depthAs());
            }
            case Rel.Nearest x -> {
                rel(out.writeByte(NEAREST), x.input());
                text(out, x.source());
                text(out, x.space());
                out.writeByte(code(SCORE_MODES, x.mode()));
                vec(out, x.query());
                Varint.write(out, x.k());
                optional(out, x.scoreAs());
            }
            case Rel.Distinct x -> {
                rel(out.writeByte(DISTINCT), x.input());
                exprs(out, x.keys());
            }
            case Rel.Fetch f -> {
                rel(out.writeByte(FETCH), f.input());
                Varint.write(out, f.paths().size());
                for (Rel.FetchPath p : f.paths()) {
                    text(out, p.source());
                    Varint.write(out, p.references().size());
                    for (String ref : p.references()) {
                        text(out, ref);
                    }
                }
            }
        }
    }

    private static void vec(ByteWriter out, Vec v) {
        out.writeByte(v.type().code());
        Varint.write(out, v.dims());
        byte[] b = v.encoded();
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    private static void labels(ByteWriter out, List<String> labels) {
        Varint.write(out, labels.size());
        for (String l : labels) {
            text(out, l);
        }
    }

    /** A name a node may leave out: a flag, then the name if present. */
    private static void optional(ByteWriter out, String name) {
        out.writeByte(name == null ? 0 : 1);
        if (name != null) {
            text(out, name);
        }
    }

    private static void named(ByteWriter out, List<Rel.Named> ns) {
        Varint.write(out, ns.size());
        for (Rel.Named n : ns) {
            text(out, n.name());
            expr(out, n.expr());
        }
    }

    private static void text(ByteWriter out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    private static <E> int code(E[] table, E e) {
        for (int i = 0; i < table.length; i++) {
            if (table[i] == e) {
                return i;
            }
        }
        throw new IllegalStateException("no code for " + e);
    }

    // ---------------------------------------------------------------- reading

    private static void deeper(int depth) {
        if (depth > MAX_DEPTH) {
            throw new MalformedException("plan IR nested deeper than " + MAX_DEPTH);
        }
    }

    private static Expr expr(ByteReader in, int depth) {
        deeper(depth);
        int tag = in.readByte();
        int d = depth + 1;
        return switch (tag) {
            case COL -> new Expr.Col(text(in), text(in));
            case LIT -> {
                ColumnType t = type(in);
                int n = Varint.readLength(in, in.remaining());
                yield new Expr.Lit(t, RowCodec.decode(List.of(t), in.readBytes(n)).get(0));
            }
            case CMP -> new Expr.Cmp(of(CMP_OPS, in), expr(in, d), expr(in, d));
            case AND -> new Expr.And(exprs(in, d));
            case OR -> new Expr.Or(exprs(in, d));
            case NOT -> new Expr.Not(expr(in, d));
            case IS_NULL -> new Expr.IsNull(expr(in, d));
            case ARITH -> new Expr.Arith(of(ARITH_OPS, in), expr(in, d), expr(in, d));
            case NEG -> new Expr.Neg(expr(in, d));
            case CAST -> new Expr.Cast(expr(in, d), type(in));
            case STARTS_WITH -> new Expr.StartsWith(expr(in, d), expr(in, d));
            case IN -> new Expr.In(expr(in, d), exprs(in, d));
            case SIMILARITY -> new Expr.Similarity(of(SCORE_MODES, in), text(in), text(in), vec(in));
            case JSON_PATH -> {
                Expr json = expr(in, d);
                int n = Varint.readLength(in, in.remaining());
                List<Expr.Step> path = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    int kind = in.readByte();
                    path.add(switch (kind) {
                        case FIELD -> new Expr.Field(text(in));
                        case INDEX -> new Expr.Index(Varint.readLength(in, Integer.MAX_VALUE));
                        default -> throw new MalformedException("json path step " + kind);
                    });
                }
                yield new Expr.JsonPath(json, path, type(in));
            }
            default -> throw new MalformedException("expression tag " + tag);
        };
    }

    private static List<Expr> exprs(ByteReader in, int depth) {
        int n = Varint.readLength(in, in.remaining());
        List<Expr> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(expr(in, depth));
        }
        return out;
    }

    private static Rel rel(ByteReader in, int depth) {
        deeper(depth);
        int tag = in.readByte();
        int d = depth + 1;
        return switch (tag) {
            case SCAN -> new Rel.Scan(text(in), text(in));
            case UNDER -> new Rel.Under(text(in), text(in), expr(in, d));
            case WITH -> new Rel.With(rel(in, d), text(in), text(in), text(in));
            case WITHOUT -> new Rel.Without(rel(in, d), text(in), text(in));
            case FILTER -> new Rel.Filter(rel(in, d), expr(in, d));
            case PROJECT -> {
                Rel input = rel(in, d);
                List<Rel.Named> outputs = named(in, d);
                yield new Rel.Project(input, outputs, text(in));
            }
            case JOIN -> new Rel.Join(of(JOIN_KINDS, in), rel(in, d), rel(in, d), expr(in, d));
            case FOLLOW -> new Rel.Follow(rel(in, d), text(in), text(in), text(in), of(JOIN_KINDS, in));
            case GROUP -> {
                Rel input = rel(in, d);
                List<Rel.Named> keys = named(in, d);
                int n = Varint.readLength(in, in.remaining());
                List<Rel.Agg> aggs = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    String name = text(in);
                    Rel.AggFn fn = of(AGG_FNS, in);
                    int has = in.readByte();
                    if (has > 1) {
                        throw new MalformedException("aggregate argument flag " + has);
                    }
                    aggs.add(new Rel.Agg(name, fn, has == 1 ? expr(in, d) : null));
                }
                yield new Rel.GroupBy(input, keys, aggs, text(in));
            }
            case SORT -> {
                Rel input = rel(in, d);
                int n = Varint.readLength(in, in.remaining());
                List<Rel.SortKey> keys = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    Expr e = expr(in, d);
                    int desc = in.readByte();
                    if (desc > 1) {
                        throw new MalformedException("sort direction " + desc);
                    }
                    keys.add(new Rel.SortKey(e, desc == 1));
                }
                yield new Rel.Sort(input, keys);
            }
            case LIMIT -> new Rel.Limit(rel(in, d), Varint.read(in), Varint.read(in));
            case FETCH -> {
                Rel input = rel(in, d);
                int n = Varint.readLength(in, in.remaining());
                List<Rel.FetchPath> paths = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    String source = text(in);
                    int m = Varint.readLength(in, in.remaining());
                    List<String> refs = new ArrayList<>(m);
                    for (int k = 0; k < m; k++) {
                        refs.add(text(in));
                    }
                    paths.add(new Rel.FetchPath(source, refs));
                }
                yield new Rel.Fetch(input, paths);
            }
            case EXPAND -> new Rel.Expand(rel(in, d), text(in), text(in), labels(in), of(DIRECTIONS, in),
                    optional(in), text(in), of(JOIN_KINDS, in));
            case REACH -> new Rel.Reach(rel(in, d), text(in), text(in), labels(in), of(DIRECTIONS, in), depth(in),
                    depth(in), text(in), optional(in));
            case DISTINCT -> new Rel.Distinct(rel(in, d), exprs(in, d));
            case NEAREST -> new Rel.Nearest(rel(in, d), text(in), text(in), of(SCORE_MODES, in), vec(in), Varint.read(in),
                    optional(in));
            default -> throw new MalformedException("relation tag " + tag);
        };
    }

    private static Vec vec(ByteReader in) {
        int code = in.readByte();
        ElementType type;
        try {
            type = ElementType.ofCode(code);
        } catch (IllegalArgumentException e) {
            throw new MalformedException("element type code " + code);
        }
        int dims = Varint.readLength(in, Vec.MAX_DIMENSIONS);
        int n = Varint.readLength(in, in.remaining());
        return Vec.decode(type, dims, in.readBytes(n));
    }

    private static List<String> labels(ByteReader in) {
        int n = Varint.readLength(in, in.remaining());
        List<String> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            out.add(text(in));
        }
        return out;
    }

    private static String optional(ByteReader in) {
        int has = in.readByte();
        if (has > 1) {
            throw new MalformedException("optional name flag " + has);
        }
        return has == 1 ? text(in) : null;
    }

    /** A reach's depth bound; the node checks the range, this only that it is an int. */
    private static int depth(ByteReader in) {
        long v = Varint.read(in);
        if (v < 0 || v > Integer.MAX_VALUE) {
            throw new MalformedException("a reach depth of " + v);
        }
        return (int) v;
    }

    private static List<Rel.Named> named(ByteReader in, int depth) {
        int n = Varint.readLength(in, in.remaining());
        List<Rel.Named> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            String name = text(in);
            out.add(new Rel.Named(name, expr(in, depth)));
        }
        return out;
    }

    private static String text(ByteReader in) {
        int n = Varint.readLength(in, in.remaining());
        byte[] b = in.readBytes(n);
        String s = new String(b, StandardCharsets.UTF_8);
        if (!java.util.Arrays.equals(s.getBytes(StandardCharsets.UTF_8), b)) {
            throw new MalformedException("a name that is not UTF-8");
        }
        return s;
    }

    private static ColumnType type(ByteReader in) {
        int code = in.readByte();
        try {
            return ColumnType.ofCode(code);
        } catch (IllegalArgumentException e) {
            throw new MalformedException("type code " + code);
        }
    }

    private static <E> E of(E[] table, ByteReader in) {
        int code = in.readByte();
        if (code >= table.length) {
            throw new MalformedException("code " + code);
        }
        return table[code];
    }
}
