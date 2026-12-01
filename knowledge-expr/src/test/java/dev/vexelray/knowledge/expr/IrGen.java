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
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/** Random values of every column type and random plan IR, weighted toward the edges. */
final class IrGen {

    private IrGen() {
    }

    static final ColumnType[] TYPES = ColumnType.values();

    static final String[] TEXTS = {"", "a", "b", "ab", "\0", "é", "😀", "z\"\\\n", "true", "null", "(x)"};

    static final String[] NAMES = {"a", "b", "age", "name", "p", "q", "true", "false", "null", "x_1", "_"};

    static Object value(ColumnType t, Random r) {
        if (r.nextInt(8) == 0) {
            return null;
        }
        if (t.isArray()) {
            List<Object> items = new ArrayList<>();
            for (int i = r.nextInt(4); i > 0; i--) {
                items.add(value(t.elementType(), r));
            }
            return items;
        }
        return switch (t) {
            case BOOL -> r.nextBoolean();
            case INT4 -> pick(r, 0, 1, -1, Integer.MIN_VALUE, Integer.MAX_VALUE, r.nextInt());
            case INT8 -> pick(r, 0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, r.nextLong());
            case FLOAT8 -> pick(r, 0.0, -0.0, 1.5, Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY,
                    Double.MIN_VALUE, -Double.MAX_VALUE, r.nextGaussian() * 1e9, Double.longBitsToDouble(r.nextLong()));
            case TEXT -> TEXTS[r.nextInt(TEXTS.length)] + (r.nextBoolean() ? TEXTS[r.nextInt(TEXTS.length)] : "");
            case BYTES -> {
                byte[] b = new byte[r.nextInt(4)];
                r.nextBytes(b);
                yield b;
            }
            case UUID -> pick(r, new UUID(0, 0), new UUID(-1, -1), new UUID(r.nextLong(), r.nextLong()));
            case TIMESTAMP -> ColumnType.fromMicros(pick(r, 0L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, r.nextLong()));
            case ID -> Id.of(r.nextLong() >>> 16, r.nextInt(0x10000), r.nextInt(0x10000), r.nextInt(0x10000));
            case DECIMAL -> pick(r, BigDecimal.ZERO, new BigDecimal("1.50"), new BigDecimal("-0.105"),
                    new BigDecimal("1E+5"), new BigDecimal(BigInteger.ONE, 400),
                    new BigDecimal(new BigInteger(60, r), r.nextInt(40) - 20).multiply(BigDecimal.valueOf(r.nextBoolean() ? 1 : -1)));
            case JSON -> json(r, 3);
            default -> throw new IllegalStateException(t.toString());
        };
    }

    static Json json(Random r, int depth) {
        return switch (r.nextInt(depth > 0 ? 6 : 4)) {
            case 0 -> Json.NULL;
            case 1 -> Json.of(r.nextBoolean());
            case 2 -> Json.of(new BigDecimal(r.nextInt(2000) - 1000).movePointLeft(r.nextInt(4)));
            case 3 -> Json.of(TEXTS[r.nextInt(TEXTS.length)]);
            case 4 -> {
                List<Json> items = new ArrayList<>();
                for (int i = r.nextInt(3); i > 0; i--) {
                    items.add(json(r, depth - 1));
                }
                yield new Json.Arr(items);
            }
            default -> {
                Map<String, Json> fields = new LinkedHashMap<>();
                for (int i = r.nextInt(3); i > 0; i--) {
                    fields.put(TEXTS[r.nextInt(TEXTS.length)], json(r, depth - 1));
                }
                yield new Json.Obj(fields);
            }
        };
    }

    static String name(Random r) {
        return NAMES[r.nextInt(NAMES.length)];
    }

    /** A random expression: well-formed IR, not necessarily well-typed. */
    static Expr expr(Random r, int depth) {
        int kind = r.nextInt(depth > 0 ? 15 : 2);
        return switch (kind) {
            case 0 -> new Expr.Col(r.nextBoolean() ? "" : name(r), name(r));
            case 1 -> {
                ColumnType t = TYPES[r.nextInt(TYPES.length)];
                yield new Expr.Lit(t, value(t, r));
            }
            case 2 -> new Expr.Cmp(Expr.CmpOp.values()[r.nextInt(6)], expr(r, depth - 1), expr(r, depth - 1));
            case 3 -> new Expr.And(exprs(r, depth, 2));
            case 4 -> new Expr.Or(exprs(r, depth, 2));
            case 5 -> new Expr.Not(expr(r, depth - 1));
            case 6 -> new Expr.IsNull(expr(r, depth - 1));
            case 7 -> new Expr.Arith(Expr.ArithOp.values()[r.nextInt(5)], expr(r, depth - 1), expr(r, depth - 1));
            case 8 -> new Expr.Neg(expr(r, depth - 1));
            case 9 -> new Expr.Cast(expr(r, depth - 1), TYPES[r.nextInt(TYPES.length)]);
            case 10 -> new Expr.StartsWith(expr(r, depth - 1), expr(r, depth - 1));
            case 11 -> new Expr.In(expr(r, depth - 1), exprs(r, depth, 1));
            case 12 -> new Expr.Similarity(pick(r, ScoreMode.values()), space(r), name(r), vec(r));
            default -> {
                List<Expr.Step> path = new ArrayList<>();
                for (int i = r.nextInt(3); i > 0; i--) {
                    path.add(r.nextBoolean() ? new Expr.Field(TEXTS[r.nextInt(TEXTS.length)])
                            : new Expr.Index(r.nextInt(3)));
                }
                yield new Expr.JsonPath(expr(r, depth - 1), path,
                        pick(r, ColumnType.JSON, ColumnType.TEXT, ColumnType.BOOL, ColumnType.DECIMAL));
            }
        };
    }

    private static List<Expr> exprs(Random r, int depth, int min) {
        List<Expr> out = new ArrayList<>();
        for (int i = min + r.nextInt(3); i > 0; i--) {
            out.add(expr(r, depth - 1));
        }
        return out;
    }

    static Rel rel(Random r, int depth) {
        int kind = r.nextInt(depth > 0 ? 17 : 2);
        return switch (kind) {
            case 0 -> new Rel.Scan(name(r), name(r));
            case 1 -> new Rel.Under(name(r), name(r), expr(r, 1));
            case 2 -> new Rel.With(rel(r, depth - 1), name(r), name(r), name(r));
            case 3 -> new Rel.Without(rel(r, depth - 1), name(r), name(r));
            case 4 -> new Rel.Filter(rel(r, depth - 1), expr(r, 2));
            case 5 -> new Rel.Project(rel(r, depth - 1), named(r, 1), name(r));
            case 6 -> new Rel.Join(pick(r, Rel.JoinKind.INNER, Rel.JoinKind.LEFT), rel(r, depth - 1), rel(r, depth - 1),
                    expr(r, 2));
            case 7 -> new Rel.Follow(rel(r, depth - 1), name(r), name(r), name(r),
                    pick(r, Rel.JoinKind.INNER, Rel.JoinKind.LEFT));
            case 8 -> {
                List<Rel.Agg> aggs = new ArrayList<>();
                for (int i = r.nextInt(3); i > 0; i--) {
                    Rel.AggFn fn = Rel.AggFn.values()[r.nextInt(5)];
                    aggs.add(new Rel.Agg(name(r), fn, fn == Rel.AggFn.COUNT && r.nextBoolean() ? null : expr(r, 1)));
                }
                List<Rel.Named> keys = aggs.isEmpty() ? named(r, 1) : named(r, 0);
                yield new Rel.GroupBy(rel(r, depth - 1), keys, aggs, name(r));
            }
            case 9 -> {
                List<Rel.SortKey> keys = new ArrayList<>();
                for (int i = 1 + r.nextInt(2); i > 0; i--) {
                    keys.add(new Rel.SortKey(expr(r, 1), r.nextBoolean()));
                }
                yield new Rel.Sort(rel(r, depth - 1), keys);
            }
            case 10 -> new Rel.Limit(rel(r, depth - 1), pick(r, 0L, 10L, Long.MAX_VALUE), pick(r, 0L, 3L));
            case 11 -> {
                String node = name(r);
                String edge = r.nextBoolean() ? null : name(r);
                yield new Rel.Expand(rel(r, depth - 1), name(r), name(r), labels(r), pick(r, Rel.Direction.values()),
                        node.equals(edge) ? null : edge, node, pick(r, Rel.JoinKind.INNER, Rel.JoinKind.LEFT));
            }
            case 12 -> {
                String node = name(r);
                String d = r.nextBoolean() ? null : name(r);
                int min = pick(r, 0, 1, 2, Rel.MAX_REACH);
                yield new Rel.Reach(rel(r, depth - 1), name(r), name(r), labels(r), pick(r, Rel.Direction.values()),
                        min, pick(r, min, Math.min(min + 3, Rel.MAX_REACH), Rel.MAX_REACH), node,
                        node.equals(d) ? null : d);
            }
            case 13 -> new Rel.Distinct(rel(r, depth - 1), exprs(r, 1, 1));
            case 14 -> {
                String source = name(r);
                String score = r.nextBoolean() ? null : name(r);
                yield new Rel.Nearest(rel(r, depth - 1), source, space(r), pick(r, ScoreMode.values()), vec(r),
                        pick(r, 1L, 10L, Long.MAX_VALUE), source.equals(score) ? null : score);
            }
            default -> {
                List<Rel.FetchPath> paths = new ArrayList<>();
                for (int i = 1 + r.nextInt(2); i > 0; i--) {
                    paths.add(new Rel.FetchPath(name(r), r.nextBoolean() ? List.of(name(r)) : List.of(name(r), name(r))));
                }
                yield new Rel.Fetch(rel(r, depth - 1), paths);
            }
        };
    }

    /** An embedding space's name: a base, or a key. */
    static String space(Random r) {
        return pick(r, "doc", "doc@v1", "a_b@2024_06", "_@x");
    }

    /** A vector of each element type, 1 to 9 dimensions, with zeros, negative zeros and extremes. */
    static Vec vec(Random r) {
        int dims = 1 + r.nextInt(9);
        return switch (pick(r, ElementType.values())) {
            case FLOAT32 -> {
                float[] f = new float[dims];
                for (int i = 0; i < dims; i++) {
                    f[i] = pick(r, 0f, -0f, 1f, -2.5f, Float.MAX_VALUE, Float.MIN_VALUE, (float) r.nextGaussian());
                }
                yield Vec.float32(f);
            }
            case FLOAT16 -> {
                short[] h = new short[dims];
                for (int i = 0; i < dims; i++) {
                    short s;
                    do {
                        s = (short) r.nextInt();
                    } while (!Float.isFinite(Float.float16ToFloat(s)));
                    h[i] = s;
                }
                yield Vec.float16(h);
            }
            case INT8 -> {
                byte[] b = new byte[dims];
                r.nextBytes(b);
                yield Vec.int8(pick(r, 1f, 0.01f, Float.MIN_VALUE, 3e38f), b);
            }
        };
    }

    /** One to three distinct labels: names, or table.column. */
    static List<String> labels(Random r) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (int i = 1 + r.nextInt(3); i > 0; i--) {
            out.add(r.nextBoolean() ? name(r) : name(r) + "." + name(r));
        }
        return List.copyOf(out);
    }

    private static List<Rel.Named> named(Random r, int min) {
        List<Rel.Named> out = new ArrayList<>();
        for (int i = min + r.nextInt(3); i > 0; i--) {
            out.add(new Rel.Named(name(r), expr(r, 1)));
        }
        return out;
    }

    @SafeVarargs
    static <T> T pick(Random r, T... options) {
        return options[r.nextInt(options.length)];
    }
}
