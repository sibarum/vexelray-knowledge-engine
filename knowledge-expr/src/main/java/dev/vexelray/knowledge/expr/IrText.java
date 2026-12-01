package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Json;
import dev.vexelray.knowledge.api.query.Expr;
import dev.vexelray.knowledge.api.query.Rel;
import dev.vexelray.knowledge.api.vector.ElementType;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * The text form of the plan IR (slice 2 plan §7.8): S-expressions, read by {@link #parseExpr} and {@link #parseRel}
 * and written canonically by {@link #print}, so that {@code parse(print(x))} equals {@code x}. Check constraints are
 * written in it, and {@code EXPLAIN} shows it.
 *
 * <pre>
 * expressions
 *   age  p.age  (col p true)        a column: bare, or source.column; (col [source] name) for any name
 *   18  -3                          int4 (int8 if it does not fit)
 *   1.50  2e3                       decimal, exactly as written
 *   "text"  true  false             text and bool, strings with JSON escapes
 *   (int8 5) (float8 1.5) (decimal 15) (bytes "00ff") (uuid "...") (timestamp "2026-11-29T00:00:00Z")
 *   (id "0123456789abcdef01234567") (json "{\"a\":1}") (int4_array 1 null 3)    typed literals
 *   (null int4)                     a typed null
 *   (= a b) (!= a b) (&lt; a b) (&lt;= a b) (&gt; a b) (&gt;= a b)
 *   (and a b ...) (or a b ...) (not a) (is-null a)
 *   (+ a b) (- a b) (* a b) (/ a b) (% a b) (neg a) (cast a int8)
 *   (starts-with a b) (in a b c ...) (get a text "field" 0 ...)
 * relations
 *   (scan type as) (under type as expr) (with rel source extension as) (without rel source extension)
 *   (filter rel expr) (project rel as (name expr) ...) (join inner|left rel rel expr)
 *   (follow rel source reference as inner|left)
 *   (group rel as (keys (name expr) ...) (aggs (name count|sum|min|max|avg [expr]) ...))
 *   (sort rel (asc expr) (desc expr) ...) (limit rel count offset) (fetch rel (source reference ...) ...)
 * traversals (slice 3 plan §7.4); - for a binding left out
 *   (expand rel source graph (label ...) out|in|both edge-as|- node-as inner|left)
 *   (reach rel source graph (label ...) out|in|both min max node-as depth-as|-)
 *   (distinct rel expr ...)
 * vectors (slice 4 plan §6); a space is a key (doc@v1) or a base name (doc)
 *   (vec float32|float16|int8 dims "base64")       a vector: its stored encoding, base64
 *   (similarity dot|cosine|l2|l2_unit space source vec)
 *   (nearest rel source space dot|cosine|l2|l2_unit vec k score-as|-)
 * </pre>
 */
public final class IrText {

    private IrText() {
    }

    // ---------------------------------------------------------------- printing

    public static String print(Expr e) {
        StringBuilder out = new StringBuilder();
        expr(out, e);
        return out.toString();
    }

    public static String print(Rel r) {
        StringBuilder out = new StringBuilder();
        rel(out, r);
        return out.toString();
    }

    private static void expr(StringBuilder out, Expr e) {
        switch (e) {
            case Expr.Col c -> {
                if (c.column().equals("true") || c.column().equals("false") || c.column().equals("null")) {
                    out.append("(col ").append(c.source().isEmpty() ? "" : c.source() + " ").append(c.column())
                            .append(')');
                } else {
                    out.append(c.source().isEmpty() ? "" : c.source() + ".").append(c.column());
                }
            }
            case Expr.Lit l -> literal(out, l.type(), l.value());
            case Expr.Cmp c -> form(out, switch (c.op()) {
                case EQ -> "=";
                case NE -> "!=";
                case LT -> "<";
                case LE -> "<=";
                case GT -> ">";
                case GE -> ">=";
            }, List.of(c.left(), c.right()));
            case Expr.And a -> form(out, "and", a.operands());
            case Expr.Or o -> form(out, "or", o.operands());
            case Expr.Not n -> form(out, "not", List.of(n.operand()));
            case Expr.IsNull n -> form(out, "is-null", List.of(n.operand()));
            case Expr.Arith a -> form(out, switch (a.op()) {
                case ADD -> "+";
                case SUB -> "-";
                case MUL -> "*";
                case DIV -> "/";
                case MOD -> "%";
            }, List.of(a.left(), a.right()));
            case Expr.Neg n -> form(out, "neg", List.of(n.operand()));
            case Expr.Cast c -> {
                out.append("(cast ");
                expr(out, c.operand());
                out.append(' ').append(typeName(c.type())).append(')');
            }
            case Expr.StartsWith s -> form(out, "starts-with", List.of(s.text(), s.prefix()));
            case Expr.In in -> {
                List<Expr> all = new ArrayList<>();
                all.add(in.value());
                all.addAll(in.options());
                form(out, "in", all);
            }
            case Expr.Similarity s -> {
                out.append("(similarity ").append(lower(s.mode())).append(' ').append(s.space()).append(' ')
                        .append(s.source()).append(' ');
                vec(out, s.query());
                out.append(')');
            }
            case Expr.JsonPath p -> {
                out.append("(get ");
                expr(out, p.json());
                out.append(' ').append(typeName(p.as()));
                for (Expr.Step s : p.path()) {
                    out.append(' ');
                    switch (s) {
                        case Expr.Field f -> quote(out, f.name());
                        case Expr.Index i -> out.append(i.index());
                    }
                }
                out.append(')');
            }
        }
    }

    private static void form(StringBuilder out, String op, List<Expr> args) {
        out.append('(').append(op);
        for (Expr a : args) {
            out.append(' ');
            expr(out, a);
        }
        out.append(')');
    }

    private static void literal(StringBuilder out, ColumnType t, Object v) {
        if (v == null) {
            out.append("(null ").append(typeName(t)).append(')');
            return;
        }
        switch (t) {
            case INT4 -> out.append(v);
            case TEXT -> quote(out, (String) v);
            case BOOL -> out.append(v);
            default -> {
                out.append('(').append(typeName(t)).append(' ');
                if (t.isArray()) {
                    List<?> items = (List<?>) v;
                    for (int i = 0; i < items.size(); i++) {
                        if (i > 0) {
                            out.append(' ');
                        }
                        element(out, t.elementType(), items.get(i));
                    }
                } else {
                    scalar(out, t, v);
                }
                out.append(')');
            }
        }
    }

    private static void element(StringBuilder out, ColumnType t, Object v) {
        if (v == null) {
            out.append("null");
        } else if (t == ColumnType.TEXT) {
            quote(out, (String) v);
        } else {
            scalar(out, t, v);
        }
    }

    /** A scalar value's token in a typed literal: numbers and bools bare, the rest quoted. */
    private static void scalar(StringBuilder out, ColumnType t, Object v) {
        switch (t) {
            case BOOL, INT4, INT8 -> out.append(v);
            case FLOAT8 -> out.append(Double.toString((Double) v));
            case DECIMAL -> out.append(((BigDecimal) v).toString());
            case TEXT -> quote(out, (String) v);
            case BYTES -> quote(out, HexFormat.of().formatHex((byte[]) v));
            case UUID, ID -> quote(out, v.toString());
            case TIMESTAMP -> quote(out, v.toString());
            case JSON -> quote(out, v.toString());
            default -> throw new IllegalStateException(t + " is not a scalar");
        }
    }

    private static void rel(StringBuilder out, Rel r) {
        switch (r) {
            case Rel.Scan s -> out.append("(scan ").append(s.type()).append(' ').append(s.as()).append(')');
            case Rel.Under u -> {
                out.append("(under ").append(u.type()).append(' ').append(u.as()).append(' ');
                expr(out, u.ancestor());
                out.append(')');
            }
            case Rel.With w -> {
                out.append("(with ");
                rel(out, w.input());
                out.append(' ').append(w.source()).append(' ').append(w.extension()).append(' ').append(w.as())
                        .append(')');
            }
            case Rel.Without w -> {
                out.append("(without ");
                rel(out, w.input());
                out.append(' ').append(w.source()).append(' ').append(w.extension()).append(')');
            }
            case Rel.Filter f -> {
                out.append("(filter ");
                rel(out, f.input());
                out.append(' ');
                expr(out, f.predicate());
                out.append(')');
            }
            case Rel.Project p -> {
                out.append("(project ");
                rel(out, p.input());
                out.append(' ').append(p.as());
                named(out, p.outputs());
                out.append(')');
            }
            case Rel.Join j -> {
                out.append("(join ").append(j.kind().name().toLowerCase(Locale.ROOT)).append(' ');
                rel(out, j.left());
                out.append(' ');
                rel(out, j.right());
                out.append(' ');
                expr(out, j.on());
                out.append(')');
            }
            case Rel.Follow f -> {
                out.append("(follow ");
                rel(out, f.input());
                out.append(' ').append(f.source()).append(' ').append(f.reference()).append(' ').append(f.as())
                        .append(' ').append(f.kind().name().toLowerCase(Locale.ROOT)).append(')');
            }
            case Rel.GroupBy g -> {
                out.append("(group ");
                rel(out, g.input());
                out.append(' ').append(g.as()).append(" (keys");
                named(out, g.keys());
                out.append(") (aggs");
                for (Rel.Agg a : g.aggregates()) {
                    out.append(" (").append(a.name()).append(' ').append(a.fn().name().toLowerCase(Locale.ROOT));
                    if (a.arg() != null) {
                        out.append(' ');
                        expr(out, a.arg());
                    }
                    out.append(')');
                }
                out.append("))");
            }
            case Rel.Sort s -> {
                out.append("(sort ");
                rel(out, s.input());
                for (Rel.SortKey k : s.keys()) {
                    out.append(k.descending() ? " (desc " : " (asc ");
                    expr(out, k.expr());
                    out.append(')');
                }
                out.append(')');
            }
            case Rel.Limit l -> {
                out.append("(limit ");
                rel(out, l.input());
                out.append(' ').append(l.count()).append(' ').append(l.offset()).append(')');
            }
            case Rel.Expand x -> {
                out.append("(expand ");
                rel(out, x.input());
                out.append(' ').append(x.source()).append(' ').append(x.graph()).append(' ');
                labels(out, x.labels());
                out.append(' ').append(x.direction().name().toLowerCase(Locale.ROOT)).append(' ')
                        .append(x.edgeAs() == null ? ABSENT : x.edgeAs()).append(' ').append(x.nodeAs()).append(' ')
                        .append(x.kind().name().toLowerCase(Locale.ROOT)).append(')');
            }
            case Rel.Reach x -> {
                out.append("(reach ");
                rel(out, x.input());
                out.append(' ').append(x.source()).append(' ').append(x.graph()).append(' ');
                labels(out, x.labels());
                out.append(' ').append(x.direction().name().toLowerCase(Locale.ROOT)).append(' ').append(x.min())
                        .append(' ').append(x.max()).append(' ').append(x.nodeAs()).append(' ')
                        .append(x.depthAs() == null ? ABSENT : x.depthAs()).append(')');
            }
            case Rel.Nearest x -> {
                out.append("(nearest ");
                rel(out, x.input());
                out.append(' ').append(x.source()).append(' ').append(x.space()).append(' ').append(lower(x.mode()))
                        .append(' ');
                vec(out, x.query());
                out.append(' ').append(x.k()).append(' ').append(x.scoreAs() == null ? ABSENT : x.scoreAs()).append(')');
            }
            case Rel.Distinct x -> {
                out.append("(distinct ");
                rel(out, x.input());
                for (Expr k : x.keys()) {
                    out.append(' ');
                    expr(out, k);
                }
                out.append(')');
            }
            case Rel.Fetch f -> {
                out.append("(fetch ");
                rel(out, f.input());
                for (Rel.FetchPath p : f.paths()) {
                    out.append(" (").append(p.source());
                    for (String ref : p.references()) {
                        out.append(' ').append(ref);
                    }
                    out.append(')');
                }
                out.append(')');
            }
        }
    }

    private static String lower(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }

    /** A vector: its element type, dimensions and stored encoding in base64. */
    private static void vec(StringBuilder out, Vec v) {
        out.append("(vec ").append(lower(v.type())).append(' ').append(v.dims()).append(' ');
        quote(out, Base64.getEncoder().encodeToString(v.encoded()));
        out.append(')');
    }

    /** What the text form writes for a binding a traversal leaves out: not a name, so never one. */
    private static final String ABSENT = "-";

    private static void labels(StringBuilder out, List<String> labels) {
        out.append('(').append(String.join(" ", labels)).append(')');
    }

    private static void named(StringBuilder out, List<Rel.Named> outputs) {
        for (Rel.Named n : outputs) {
            out.append(" (").append(n.name()).append(' ');
            expr(out, n.expr());
            out.append(')');
        }
    }

    private static void quote(StringBuilder out, String s) {
        out.append(new Json.Str(s));
    }

    static String typeName(ColumnType t) {
        return t.name().toLowerCase(Locale.ROOT);
    }

    // ---------------------------------------------------------------- parsing

    /** A parsed S-expression: an atom (a bare token or a string) or a list. */
    private sealed interface Sx {
        String where();
    }

    private record Atom(String token, boolean quoted, String where) implements Sx {
    }

    private record Lst(List<Sx> items, String where) implements Sx {
    }

    /**
     * Reads an expression.
     *
     * @throws ExprException if the text is not one
     */
    public static Expr parseExpr(String text) {
        try {
            return expr(read(text));
        } catch (IllegalArgumentException e) {
            throw new ExprException(e.getMessage());
        }
    }

    /**
     * Reads a relation.
     *
     * @throws ExprException if the text is not one
     */
    public static Rel parseRel(String text) {
        try {
            return rel(read(text));
        } catch (IllegalArgumentException e) {
            throw new ExprException(e.getMessage());
        }
    }

    private static Sx read(String text) {
        Reader r = new Reader(text);
        Sx sx = r.next(0);
        r.space();
        if (r.i != text.length()) {
            throw new ExprException("text after the end at " + r.i);
        }
        return sx;
    }

    private static final class Reader {
        private static final int MAX_DEPTH = 1000;
        private final String s;
        private int i;

        Reader(String s) {
            this.s = s;
        }

        void space() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) {
                i++;
            }
        }

        Sx next(int depth) {
            if (depth > MAX_DEPTH) {
                throw new ExprException("nested deeper than " + MAX_DEPTH);
            }
            space();
            if (i >= s.length()) {
                throw new ExprException("unexpected end of text");
            }
            String where = "at " + i;
            char c = s.charAt(i);
            if (c == '(') {
                i++;
                List<Sx> items = new ArrayList<>();
                while (true) {
                    space();
                    if (i >= s.length()) {
                        throw new ExprException("unclosed ( " + where);
                    }
                    if (s.charAt(i) == ')') {
                        i++;
                        return new Lst(items, where);
                    }
                    items.add(next(depth + 1));
                }
            }
            if (c == ')') {
                throw new ExprException("unexpected ) " + where);
            }
            if (c == '"') {
                int start = i;
                i++;
                while (i < s.length() && s.charAt(i) != '"') {
                    i += s.charAt(i) == '\\' ? 2 : 1;
                }
                if (i >= s.length()) {
                    throw new ExprException("unterminated string " + where);
                }
                i++;
                Json j;
                try {
                    j = Json.parse(s.substring(start, i));
                } catch (IllegalArgumentException e) {
                    throw new ExprException("bad string " + where + ": " + e.getMessage());
                }
                return new Atom(((Json.Str) j).value(), true, where);
            }
            int start = i;
            while (i < s.length() && !Character.isWhitespace(s.charAt(i)) && s.charAt(i) != '(' && s.charAt(i) != ')'
                    && s.charAt(i) != '"') {
                i++;
            }
            return new Atom(s.substring(start, i), false, where);
        }
    }

    private static ExprException bad(Sx sx, String what) {
        return new ExprException(what + " " + sx.where());
    }

    private static String word(Sx sx, String what) {
        if (sx instanceof Atom a && !a.quoted()) {
            return a.token();
        }
        throw bad(sx, "expected " + what);
    }

    private static String string(Sx sx, String what) {
        if (sx instanceof Atom a && a.quoted()) {
            return a.token();
        }
        throw bad(sx, "expected " + what + " as a string");
    }

    private static Lst list(Sx sx, String what) {
        if (sx instanceof Lst l && !l.items().isEmpty()) {
            return l;
        }
        throw bad(sx, "expected " + what);
    }

    private static void arity(Lst l, int n) {
        if (l.items().size() != n) {
            throw bad(l, "expected " + (n - 1) + " arguments to " + word(l.items().getFirst(), "an operator"));
        }
    }

    private static List<Expr> exprs(List<Sx> items) {
        List<Expr> out = new ArrayList<>();
        for (Sx sx : items) {
            out.add(expr(sx));
        }
        return out;
    }

    private static Expr expr(Sx sx) {
        if (sx instanceof Atom a) {
            return atom(a);
        }
        Lst l = list(sx, "an expression");
        List<Sx> it = l.items();
        String op = word(it.getFirst(), "an operator");
        ColumnType literal = typeOrNull(op);
        if (literal != null) {
            return typedLiteral(literal, l);
        }
        return switch (op) {
            case "col" -> {
                if (it.size() == 2) {
                    yield new Expr.Col("", word(it.get(1), "a column"));
                }
                arity(l, 3);
                yield new Expr.Col(word(it.get(1), "a source"), word(it.get(2), "a column"));
            }
            case "null" -> {
                arity(l, 2);
                yield new Expr.Lit(type(it.get(1)), null);
            }
            case "=", "!=", "<", "<=", ">", ">=" -> {
                arity(l, 3);
                yield new Expr.Cmp(switch (op) {
                    case "=" -> Expr.CmpOp.EQ;
                    case "!=" -> Expr.CmpOp.NE;
                    case "<" -> Expr.CmpOp.LT;
                    case "<=" -> Expr.CmpOp.LE;
                    case ">" -> Expr.CmpOp.GT;
                    default -> Expr.CmpOp.GE;
                }, expr(it.get(1)), expr(it.get(2)));
            }
            case "and" -> new Expr.And(exprs(it.subList(1, it.size())));
            case "or" -> new Expr.Or(exprs(it.subList(1, it.size())));
            case "not" -> {
                arity(l, 2);
                yield new Expr.Not(expr(it.get(1)));
            }
            case "is-null" -> {
                arity(l, 2);
                yield new Expr.IsNull(expr(it.get(1)));
            }
            case "+", "-", "*", "/", "%" -> {
                arity(l, 3);
                yield new Expr.Arith(switch (op) {
                    case "+" -> Expr.ArithOp.ADD;
                    case "-" -> Expr.ArithOp.SUB;
                    case "*" -> Expr.ArithOp.MUL;
                    case "/" -> Expr.ArithOp.DIV;
                    default -> Expr.ArithOp.MOD;
                }, expr(it.get(1)), expr(it.get(2)));
            }
            case "neg" -> {
                arity(l, 2);
                yield new Expr.Neg(expr(it.get(1)));
            }
            case "cast" -> {
                arity(l, 3);
                yield new Expr.Cast(expr(it.get(1)), type(it.get(2)));
            }
            case "starts-with" -> {
                arity(l, 3);
                yield new Expr.StartsWith(expr(it.get(1)), expr(it.get(2)));
            }
            case "in" -> {
                if (it.size() < 3) {
                    throw bad(l, "in needs a value and options");
                }
                yield new Expr.In(expr(it.get(1)), exprs(it.subList(2, it.size())));
            }
            case "similarity" -> {
                arity(l, 5);
                yield new Expr.Similarity(enumOf(ScoreMode.values(), it.get(1)), word(it.get(2), "a space"),
                        word(it.get(3), "a source"), vec(it.get(4)));
            }
            case "get" -> {
                if (it.size() < 3) {
                    throw bad(l, "get needs a value and a type");
                }
                List<Expr.Step> path = new ArrayList<>();
                for (Sx step : it.subList(3, it.size())) {
                    if (step instanceof Atom a && a.quoted()) {
                        path.add(new Expr.Field(a.token()));
                    } else {
                        path.add(new Expr.Index(integer(step)));
                    }
                }
                yield new Expr.JsonPath(expr(it.get(1)), path, type(it.get(2)));
            }
            default -> throw bad(it.getFirst(), "unknown operator " + op);
        };
    }

    private static Expr atom(Atom a) {
        if (a.quoted()) {
            return new Expr.Lit(ColumnType.TEXT, a.token());
        }
        String t = a.token();
        if (t.equals("true") || t.equals("false")) {
            return new Expr.Lit(ColumnType.BOOL, t.equals("true"));
        }
        if (t.equals("null")) {
            throw bad(a, "a null needs a type: (null int4)");
        }
        char c = t.charAt(0);
        if (c == '-' || c >= '0' && c <= '9') {
            if (t.contains(".") || t.contains("e") || t.contains("E")) {
                return new Expr.Lit(ColumnType.DECIMAL, decimal(a));
            }
            long v = longValue(a);
            return v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE
                    ? new Expr.Lit(ColumnType.INT4, (int) v) : new Expr.Lit(ColumnType.INT8, v);
        }
        int dot = t.indexOf('.');
        return dot < 0 ? new Expr.Col("", t) : new Expr.Col(t.substring(0, dot), t.substring(dot + 1));
    }

    private static Expr typedLiteral(ColumnType t, Lst l) {
        List<Sx> it = l.items();
        if (t.isArray()) {
            List<Object> items = new ArrayList<>();
            for (Sx sx : it.subList(1, it.size())) {
                items.add(sx instanceof Atom a && !a.quoted() && a.token().equals("null")
                        ? null : scalarValue(t.elementType(), sx));
            }
            return new Expr.Lit(t, items);
        }
        arity(l, 2);
        return new Expr.Lit(t, scalarValue(t, it.get(1)));
    }

    private static Object scalarValue(ColumnType t, Sx sx) {
        try {
            return switch (t) {
                case BOOL -> switch (word(sx, "true or false")) {
                    case "true" -> true;
                    case "false" -> false;
                    default -> throw bad(sx, "expected true or false");
                };
                case INT4 -> Math.toIntExact(longValue(sx));
                case INT8 -> longValue(sx);
                case FLOAT8 -> Double.parseDouble(word(sx, "a number"));
                case DECIMAL -> decimal(sx);
                case TEXT -> string(sx, "text");
                case BYTES -> HexFormat.of().parseHex(string(sx, "hex bytes"));
                case UUID -> UUID.fromString(string(sx, "a uuid"));
                case TIMESTAMP -> Instant.parse(string(sx, "a timestamp"));
                case ID -> Id.parse(string(sx, "an id"));
                case JSON -> Json.parse(string(sx, "json"));
                default -> throw bad(sx, t + " is not a scalar");
            };
        } catch (NumberFormatException | ArithmeticException | DateTimeParseException e) {
            throw bad(sx, "not a " + typeName(t) + ": " + e.getMessage());
        }
    }

    private static long longValue(Sx sx) {
        try {
            return Long.parseLong(word(sx, "an integer"));
        } catch (NumberFormatException e) {
            throw bad(sx, "not an integer");
        }
    }

    private static int integer(Sx sx) {
        long v = longValue(sx);
        if (v < 0 || v > Integer.MAX_VALUE) {
            throw bad(sx, "not an index");
        }
        return (int) v;
    }

    private static BigDecimal decimal(Sx sx) {
        try {
            return new BigDecimal(word(sx, "a decimal"));
        } catch (NumberFormatException e) {
            throw bad(sx, "not a decimal");
        }
    }

    private static ColumnType typeOrNull(String name) {
        for (ColumnType t : ColumnType.values()) {
            if (typeName(t).equals(name)) {
                return t;
            }
        }
        return null;
    }

    private static ColumnType type(Sx sx) {
        ColumnType t = typeOrNull(word(sx, "a type"));
        if (t == null) {
            throw bad(sx, "unknown type " + word(sx, "a type"));
        }
        return t;
    }

    private static Rel rel(Sx sx) {
        Lst l = list(sx, "a relation");
        List<Sx> it = l.items();
        String op = word(it.getFirst(), "a relation");
        return switch (op) {
            case "scan" -> {
                arity(l, 3);
                yield new Rel.Scan(word(it.get(1), "a type"), word(it.get(2), "a name"));
            }
            case "under" -> {
                arity(l, 4);
                yield new Rel.Under(word(it.get(1), "a type"), word(it.get(2), "a name"), expr(it.get(3)));
            }
            case "with" -> {
                arity(l, 5);
                yield new Rel.With(rel(it.get(1)), word(it.get(2), "a source"), word(it.get(3), "an extension"),
                        word(it.get(4), "a name"));
            }
            case "without" -> {
                arity(l, 4);
                yield new Rel.Without(rel(it.get(1)), word(it.get(2), "a source"), word(it.get(3), "an extension"));
            }
            case "filter" -> {
                arity(l, 3);
                yield new Rel.Filter(rel(it.get(1)), expr(it.get(2)));
            }
            case "project" -> {
                if (it.size() < 4) {
                    throw bad(l, "project needs a relation, a name and outputs");
                }
                yield new Rel.Project(rel(it.get(1)), named(it.subList(3, it.size())), word(it.get(2), "a name"));
            }
            case "join" -> {
                arity(l, 5);
                yield new Rel.Join(kind(it.get(1)), rel(it.get(2)), rel(it.get(3)), expr(it.get(4)));
            }
            case "follow" -> {
                arity(l, 6);
                yield new Rel.Follow(rel(it.get(1)), word(it.get(2), "a source"), word(it.get(3), "a reference"),
                        word(it.get(4), "a name"), kind(it.get(5)));
            }
            case "group" -> {
                arity(l, 5);
                Lst keys = list(it.get(3), "(keys ...)");
                Lst aggs = list(it.get(4), "(aggs ...)");
                if (!word(keys.items().getFirst(), "keys").equals("keys")
                        || !word(aggs.items().getFirst(), "aggs").equals("aggs")) {
                    throw bad(l, "expected (keys ...) (aggs ...)");
                }
                List<Rel.Agg> as = new ArrayList<>();
                for (Sx a : aggs.items().subList(1, aggs.items().size())) {
                    Lst al = list(a, "an aggregate");
                    if (al.items().size() < 2 || al.items().size() > 3) {
                        throw bad(al, "expected (name fn [expr])");
                    }
                    Rel.AggFn fn = enumOf(Rel.AggFn.values(), al.items().get(1));
                    as.add(new Rel.Agg(word(al.items().getFirst(), "a name"), fn,
                            al.items().size() == 3 ? expr(al.items().get(2)) : null));
                }
                yield new Rel.GroupBy(rel(it.get(1)), named(keys.items().subList(1, keys.items().size())), as,
                        word(it.get(2), "a name"));
            }
            case "sort" -> {
                if (it.size() < 3) {
                    throw bad(l, "sort needs keys");
                }
                List<Rel.SortKey> keys = new ArrayList<>();
                for (Sx k : it.subList(2, it.size())) {
                    Lst kl = list(k, "(asc expr) or (desc expr)");
                    arity(kl, 2);
                    String dir = word(kl.items().getFirst(), "asc or desc");
                    if (!dir.equals("asc") && !dir.equals("desc")) {
                        throw bad(kl, "expected asc or desc");
                    }
                    keys.add(new Rel.SortKey(expr(kl.items().get(1)), dir.equals("desc")));
                }
                yield new Rel.Sort(rel(it.get(1)), keys);
            }
            case "limit" -> {
                arity(l, 4);
                yield new Rel.Limit(rel(it.get(1)), longValue(it.get(2)), longValue(it.get(3)));
            }
            case "fetch" -> {
                if (it.size() < 3) {
                    throw bad(l, "fetch needs paths");
                }
                List<Rel.FetchPath> paths = new ArrayList<>();
                for (Sx p : it.subList(2, it.size())) {
                    Lst pl = list(p, "(source reference ...)");
                    List<String> refs = new ArrayList<>();
                    for (Sx ref : pl.items().subList(1, pl.items().size())) {
                        refs.add(word(ref, "a reference"));
                    }
                    paths.add(new Rel.FetchPath(word(pl.items().getFirst(), "a source"), refs));
                }
                yield new Rel.Fetch(rel(it.get(1)), paths);
            }
            case "expand" -> {
                arity(l, 9);
                yield new Rel.Expand(rel(it.get(1)), word(it.get(2), "a source"), word(it.get(3), "a graph"),
                        labels(it.get(4)), enumOf(Rel.Direction.values(), it.get(5)), optional(it.get(6)),
                        word(it.get(7), "a name"), kind(it.get(8)));
            }
            case "reach" -> {
                arity(l, 10);
                yield new Rel.Reach(rel(it.get(1)), word(it.get(2), "a source"), word(it.get(3), "a graph"),
                        labels(it.get(4)), enumOf(Rel.Direction.values(), it.get(5)), integer(it.get(6)),
                        integer(it.get(7)), word(it.get(8), "a name"), optional(it.get(9)));
            }
            case "nearest" -> {
                arity(l, 8);
                yield new Rel.Nearest(rel(it.get(1)), word(it.get(2), "a source"), word(it.get(3), "a space"),
                        enumOf(ScoreMode.values(), it.get(4)), vec(it.get(5)), longValue(it.get(6)), optional(it.get(7)));
            }
            case "distinct" -> {
                if (it.size() < 3) {
                    throw bad(l, "distinct needs keys");
                }
                yield new Rel.Distinct(rel(it.get(1)), exprs(it.subList(2, it.size())));
            }
            default -> throw bad(it.getFirst(), "unknown relation " + op);
        };
    }

    /** A vector: (vec type dims "base64"). */
    private static Vec vec(Sx sx) {
        Lst l = list(sx, "(vec type dims \"base64\")");
        arity(l, 4);
        if (!word(l.items().getFirst(), "vec").equals("vec")) {
            throw bad(l, "expected (vec type dims \"base64\")");
        }
        ElementType type = enumOf(ElementType.values(), l.items().get(1));
        int dims = integer(l.items().get(2));
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(string(l.items().get(3), "base64"));
        } catch (IllegalArgumentException e) {
            throw bad(l.items().get(3), "not base64");
        }
        return Vec.decode(type, dims, bytes);
    }

    private static List<String> labels(Sx sx) {
        Lst ll = list(sx, "(label ...)");
        List<String> out = new ArrayList<>();
        for (Sx label : ll.items()) {
            out.add(word(label, "a label"));
        }
        return out;
    }

    /** A binding a traversal may leave out: a name, or {@code -} for none. */
    private static String optional(Sx sx) {
        String w = word(sx, "a name or -");
        return w.equals(ABSENT) ? null : w;
    }

    private static List<Rel.Named> named(List<Sx> items) {
        List<Rel.Named> out = new ArrayList<>();
        for (Sx n : items) {
            Lst nl = list(n, "(name expr)");
            arity(nl, 2);
            out.add(new Rel.Named(word(nl.items().getFirst(), "a name"), expr(nl.items().get(1))));
        }
        return out;
    }

    private static Rel.JoinKind kind(Sx sx) {
        return enumOf(Rel.JoinKind.values(), sx);
    }

    private static <E extends Enum<E>> E enumOf(E[] values, Sx sx) {
        String w = word(sx, "a keyword");
        for (E e : values) {
            if (e.name().toLowerCase(Locale.ROOT).equals(w)) {
                return e;
            }
        }
        throw bad(sx, "unexpected " + w);
    }
}
