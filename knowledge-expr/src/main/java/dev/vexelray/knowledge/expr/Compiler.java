package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Json;
import dev.vexelray.knowledge.api.query.Expr;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;

/**
 * Types an expression against a {@link Scope} and builds its evaluator (slice 2 plan §7.8), following
 * {@link Expr}'s rules: three-valued logic, numeric promotion, comparison in the value order ({@link ValueOrder}).
 * Decimal division rounds to 34 significant digits, half to even ({@link MathContext#DECIMAL128}); every other
 * operation is exact or an {@link EvalException}.
 */
public final class Compiler {

    /** An evaluator for one compiled expression. */
    @FunctionalInterface
    public interface Node {
        Object eval(Bindings row);
    }

    private Compiler() {
    }

    /**
     * Types {@code expr}.
     *
     * @throws ExprException if it does not type in {@code scope}
     */
    public static Compiled compile(Expr expr, Scope scope) {
        return switch (expr) {
            case Expr.Col c -> {
                ColumnType t = scope.typeOf(c.source(), c.column());
                String source = c.source();
                String column = c.column();
                yield new Compiled(expr, t, row -> row.valueOf(source, column));
            }
            case Expr.Lit l -> {
                Object v = l.value();
                boolean mutable = v instanceof byte[] || v instanceof List<?>;
                yield new Compiled(expr, l.type(), mutable ? row -> ColumnType.copy(v) : row -> v);
            }
            case Expr.Cmp c -> comparison(c, scope);
            case Expr.And a -> logic(a.operands(), true, expr, scope);
            case Expr.Or o -> logic(o.operands(), false, expr, scope);
            case Expr.Not n -> {
                Node in = predicate(n.operand(), scope).node();
                yield new Compiled(expr, ColumnType.BOOL, row -> {
                    Object v = in.eval(row);
                    return v == null ? null : !(Boolean) v;
                });
            }
            case Expr.IsNull n -> {
                Node in = compile(n.operand(), scope).node();
                yield new Compiled(expr, ColumnType.BOOL, row -> in.eval(row) == null);
            }
            case Expr.Arith a -> arithmetic(a, scope);
            case Expr.Neg n -> {
                Compiled in = numeric(n.operand(), scope);
                Node node = in.node();
                ColumnType t = in.type();
                yield new Compiled(expr, t, row -> {
                    Object v = node.eval(row);
                    return v == null ? null : negate(t, v);
                });
            }
            case Expr.Cast c -> {
                Compiled in = numeric(c.operand(), scope);
                if (!Numeric.isNumeric(c.type())) {
                    throw new ExprException("a cast to " + c.type() + ", which is not numeric");
                }
                Node node = in.node();
                ColumnType to = c.type();
                yield new Compiled(expr, to, row -> {
                    Object v = node.eval(row);
                    return v == null ? null : Numeric.to(to, v);
                });
            }
            case Expr.StartsWith s -> {
                Node text = typed(s.text(), ColumnType.TEXT, scope).node();
                Node prefix = typed(s.prefix(), ColumnType.TEXT, scope).node();
                yield new Compiled(expr, ColumnType.BOOL, row -> {
                    Object t = text.eval(row);
                    Object p = prefix.eval(row);
                    return t == null || p == null ? null : ((String) t).startsWith((String) p);
                });
            }
            case Expr.In in -> membership(in, scope);
            case Expr.Similarity s -> {
                scope.similarity(s);
                yield new Compiled(expr, ColumnType.FLOAT8, row -> row.similarity(s));
            }
            case Expr.JsonPath p -> {
                Node json = typed(p.json(), ColumnType.JSON, scope).node();
                List<Expr.Step> path = p.path();
                ColumnType as = p.as();
                yield new Compiled(expr, as, row -> {
                    Object v = json.eval(row);
                    return v == null ? null : walk((Json) v, path, as);
                });
            }
        };
    }

    /**
     * Types {@code expr} as a predicate.
     *
     * @throws ExprException if it does not type, or is not {@code bool}
     */
    public static Compiled predicate(Expr expr, Scope scope) {
        return typed(expr, ColumnType.BOOL, scope);
    }

    private static Compiled typed(Expr expr, ColumnType want, Scope scope) {
        Compiled c = compile(expr, scope);
        if (c.type() != want) {
            throw new ExprException("expected " + want + ", found " + c.type() + ": " + IrText.print(expr));
        }
        return c;
    }

    private static Compiled numeric(Expr expr, Scope scope) {
        Compiled c = compile(expr, scope);
        if (!Numeric.isNumeric(c.type())) {
            throw new ExprException("expected a number, found " + c.type() + ": " + IrText.print(expr));
        }
        return c;
    }

    /** The two operands of an equality or order, converted to the type they compare in. */
    private record Pair(ColumnType type, Node left, Node right) {
    }

    private static Pair comparable(Expr left, Expr right, Scope scope, boolean ordered) {
        Compiled l = compile(left, scope);
        Compiled r = compile(right, scope);
        ColumnType t;
        if (Numeric.isNumeric(l.type()) && Numeric.isNumeric(r.type())) {
            t = Numeric.common(l.type(), r.type());
            if (t == null) {
                throw new ExprException("cannot compare " + l.type() + " with " + r.type() + " without a cast");
            }
        } else if (l.type() == r.type()) {
            t = l.type();
        } else {
            throw new ExprException("cannot compare " + l.type() + " with " + r.type());
        }
        if (ordered && !t.isOrdered()) {
            throw new ExprException(t + " has no order: only = and != compare it");
        }
        return new Pair(t, convert(l, t), convert(r, t));
    }

    private static Node convert(Compiled c, ColumnType to) {
        if (c.type() == to) {
            return c.node();
        }
        Node n = c.node();
        return row -> {
            Object v = n.eval(row);
            return v == null ? null : Numeric.to(to, v);
        };
    }

    private static Compiled comparison(Expr.Cmp c, Scope scope) {
        boolean ordered = c.op() != Expr.CmpOp.EQ && c.op() != Expr.CmpOp.NE;
        Pair p = comparable(c.left(), c.right(), scope, ordered);
        ColumnType t = p.type();
        Node l = p.left();
        Node r = p.right();
        Expr.CmpOp op = c.op();
        return new Compiled(c, ColumnType.BOOL, row -> {
            Object a = l.eval(row);
            Object b = r.eval(row);
            if (a == null || b == null) {
                return null;
            }
            return switch (op) {
                case EQ -> ValueOrder.equal(t, a, b);
                case NE -> !ValueOrder.equal(t, a, b);
                case LT -> ValueOrder.compare(t, a, b) < 0;
                case LE -> ValueOrder.compare(t, a, b) <= 0;
                case GT -> ValueOrder.compare(t, a, b) > 0;
                case GE -> ValueOrder.compare(t, a, b) >= 0;
            };
        });
    }

    private static Compiled logic(List<Expr> operands, boolean and, Expr expr, Scope scope) {
        List<Node> nodes = new ArrayList<>();
        for (Expr o : operands) {
            nodes.add(predicate(o, scope).node());
        }
        Boolean decisive = !and;                     // false decides an and, true decides an or
        return new Compiled(expr, ColumnType.BOOL, row -> {
            boolean unknown = false;
            for (Node n : nodes) {
                Object v = n.eval(row);
                if (v == null) {
                    unknown = true;
                } else if (v.equals(decisive)) {
                    return decisive;
                }
            }
            return unknown ? null : !decisive;
        });
    }

    private static Compiled membership(Expr.In in, Scope scope) {
        List<Pair> pairs = new ArrayList<>();
        for (Expr option : in.options()) {
            pairs.add(comparable(in.value(), option, scope, false));
        }
        return new Compiled(in, ColumnType.BOOL, row -> {
            boolean unknown = false;
            for (Pair p : pairs) {
                Object a = p.left().eval(row);
                Object b = p.right().eval(row);
                if (a == null || b == null) {
                    unknown = true;
                } else if (ValueOrder.equal(p.type(), a, b)) {
                    return true;
                }
            }
            return unknown ? null : false;
        });
    }

    private static Compiled arithmetic(Expr.Arith a, Scope scope) {
        Compiled l = numeric(a.left(), scope);
        Compiled r = numeric(a.right(), scope);
        ColumnType t = Numeric.common(l.type(), r.type());
        if (t == null) {
            throw new ExprException("cannot combine " + l.type() + " with " + r.type() + " without a cast");
        }
        Node x = convert(l, t);
        Node y = convert(r, t);
        Expr.ArithOp op = a.op();
        return new Compiled(a, t, row -> {
            Object u = x.eval(row);
            Object v = y.eval(row);
            return u == null || v == null ? null : apply(op, t, u, v);
        });
    }

    private static Object apply(Expr.ArithOp op, ColumnType t, Object u, Object v) {
        try {
            return switch (t) {
                case INT4 -> {
                    int a = (Integer) u;
                    int b = (Integer) v;
                    yield switch (op) {
                        case ADD -> Math.addExact(a, b);
                        case SUB -> Math.subtractExact(a, b);
                        case MUL -> Math.multiplyExact(a, b);
                        case DIV -> Math.divideExact(a, nonZero(b));
                        case MOD -> a % nonZero(b);
                    };
                }
                case INT8 -> {
                    long a = (Long) u;
                    long b = (Long) v;
                    yield switch (op) {
                        case ADD -> Math.addExact(a, b);
                        case SUB -> Math.subtractExact(a, b);
                        case MUL -> Math.multiplyExact(a, b);
                        case DIV -> Math.divideExact(a, nonZero(b));
                        case MOD -> a % nonZero(b);
                    };
                }
                case FLOAT8 -> {
                    double a = (Double) u;
                    double b = (Double) v;
                    yield switch (op) {
                        case ADD -> a + b;
                        case SUB -> a - b;
                        case MUL -> a * b;
                        case DIV -> a / nonZero(b);
                        case MOD -> a % nonZero(b);
                    };
                }
                case DECIMAL -> {
                    BigDecimal a = (BigDecimal) u;
                    BigDecimal b = (BigDecimal) v;
                    yield Numeric.decimal(switch (op) {
                        case ADD -> a.add(b);
                        case SUB -> a.subtract(b);
                        case MUL -> a.multiply(b);
                        case DIV -> a.divide(nonZero(b), MathContext.DECIMAL128);
                        case MOD -> a.remainder(nonZero(b));
                    });
                }
                default -> throw new IllegalStateException(t + " is not numeric");
            };
        } catch (ArithmeticException e) {
            throw new EvalException(t + " " + op + " of " + u + " and " + v + ": " + e.getMessage());
        }
    }

    private static int nonZero(int b) {
        if (b == 0) {
            throw new EvalException("division by zero");
        }
        return b;
    }

    private static long nonZero(long b) {
        if (b == 0) {
            throw new EvalException("division by zero");
        }
        return b;
    }

    private static double nonZero(double b) {
        if (b == 0) {
            throw new EvalException("division by zero");
        }
        return b;
    }

    private static BigDecimal nonZero(BigDecimal b) {
        if (b.signum() == 0) {
            throw new EvalException("division by zero");
        }
        return b;
    }

    private static Object negate(ColumnType t, Object v) {
        try {
            return switch (t) {
                case INT4 -> Math.negateExact((Integer) v);
                case INT8 -> Math.negateExact((Long) v);
                case FLOAT8 -> -(Double) v;
                case DECIMAL -> ((BigDecimal) v).negate();
                default -> throw new IllegalStateException(t + " is not numeric");
            };
        } catch (ArithmeticException e) {
            throw new EvalException("negating " + v + " overflows " + t);
        }
    }

    private static Object walk(Json v, List<Expr.Step> path, ColumnType as) {
        Json at = v;
        for (Expr.Step s : path) {
            at = switch (s) {
                case Expr.Field f -> at instanceof Json.Obj o ? o.fields().get(f.name()) : null;
                case Expr.Index i -> at instanceof Json.Arr a && i.index() < a.items().size()
                        ? a.items().get(i.index()) : null;
            };
            if (at == null) {
                return null;
            }
        }
        return switch (as) {
            case JSON -> at;
            case TEXT -> at instanceof Json.Str s ? s.value() : null;
            case BOOL -> at instanceof Json.Bool b ? b.value() : null;
            case DECIMAL -> at instanceof Json.Num n ? n.value() : null;
            default -> throw new IllegalStateException("a json path read as " + as);
        };
    }
}
