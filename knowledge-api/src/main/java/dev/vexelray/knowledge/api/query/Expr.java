package dev.vexelray.knowledge.api.query;

import dev.vexelray.knowledge.api.ColumnType;

import java.util.List;

/**
 * A scalar expression of the plan IR (slice 2 plan §7.8): plain data, holding no code. Queries, check constraints and
 * plans are built from it; the engine types and evaluates it ({@code knowledge-expr}), and it has a binary and a text
 * form that round-trip exactly.
 *
 * <p>Logic is three-valued, as in SQL: a comparison, arithmetic or path access with a {@code null} operand is
 * {@code null} (unknown); {@code and} is false if any operand is false, else unknown if any is unknown; {@code or}
 * dually; {@code not} of unknown is unknown. A filter keeps only rows where its predicate is true; a check passes
 * unless its predicate is false.
 */
public sealed interface Expr {

    /**
     * A column of a source. {@code source} is the name a relational node binds ({@link Rel.Scan#as()} and the like),
     * or empty for the one row in scope, as in a check constraint. Two sources are the engine's, read by row policies
     * (M6 plan A-6): {@code $session}, whose {@code role} is the session's role, and {@code $role}, whose column of a
     * role's name is whether the session is that role. Nothing else binds them.
     */
    record Col(String source, String column) implements Expr {

        /** The source a row policy reads the session from: {@code (col $session role)}. */
        public static final String SESSION = "$session";
        /** The source a row policy reads the session's roles from: {@code (col $role <name>)}. */
        public static final String ROLE = "$role";

        public Col {
            if (source == null) {
                source = "";
            }
            if (!source.isEmpty() && !source.equals(SESSION) && !source.equals(ROLE)) {
                Rel.checkName("source", source);
            }
            Rel.checkName("column", column);
        }
    }

    /** A literal: a value of {@code type}, or {@code null} of it. The value is checked and, if mutable, copied. */
    record Lit(ColumnType type, Object value) implements Expr {
        public Lit {
            if (type == null) {
                throw new IllegalArgumentException("a literal without a type");
            }
            value = ColumnType.copy(type.check(value));
        }

        @Override
        public Object value() {
            return ColumnType.copy(value);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Lit l && l.type == type && Values.same(value, l.value);
        }

        @Override
        public int hashCode() {
            return 31 * type.hashCode() + Values.hash(value);
        }
    }

    enum CmpOp { EQ, NE, LT, LE, GT, GE }

    /** A comparison in the operands' value order ({@link ColumnType}); {@code json} has only {@code EQ} and {@code NE}. */
    record Cmp(CmpOp op, Expr left, Expr right) implements Expr {
        public Cmp {
            Rel.nonNull(op, left, right);
        }
    }

    record And(List<Expr> operands) implements Expr {
        public And {
            operands = List.copyOf(operands);
            if (operands.size() < 2) {
                throw new IllegalArgumentException("and of fewer than two operands");
            }
        }
    }

    record Or(List<Expr> operands) implements Expr {
        public Or {
            operands = List.copyOf(operands);
            if (operands.size() < 2) {
                throw new IllegalArgumentException("or of fewer than two operands");
            }
        }
    }

    record Not(Expr operand) implements Expr {
        public Not {
            Rel.nonNull(operand);
        }
    }

    /** Whether the operand is {@code null}: never unknown. */
    record IsNull(Expr operand) implements Expr {
        public IsNull {
            Rel.nonNull(operand);
        }
    }

    enum ArithOp { ADD, SUB, MUL, DIV, MOD }

    /**
     * Arithmetic on numbers. Both operands are of one numeric type after promotion ({@code int4} to {@code int8} to
     * {@code decimal}; an integer with {@code float8} is {@code float8}; {@code decimal} with {@code float8} needs a
     * {@link Cast}). Integer overflow and division by zero are errors, not wrapped values.
     */
    record Arith(ArithOp op, Expr left, Expr right) implements Expr {
        public Arith {
            Rel.nonNull(op, left, right);
        }
    }

    record Neg(Expr operand) implements Expr {
        public Neg {
            Rel.nonNull(operand);
        }
    }

    /** A numeric value as another numeric type: exact, or an error if it does not fit. */
    record Cast(Expr operand, ColumnType type) implements Expr {
        public Cast {
            Rel.nonNull(operand, type);
        }
    }

    /** Whether a {@code text} value starts with a {@code text} prefix. */
    record StartsWith(Expr text, Expr prefix) implements Expr {
        public StartsWith {
            Rel.nonNull(text, prefix);
        }
    }

    /** Whether a value equals one of the options: {@code or} of {@code EQ}, with its unknowns. */
    record In(Expr value, List<Expr> options) implements Expr {
        public In {
            Rel.nonNull(value);
            options = List.copyOf(options);
            if (options.isEmpty()) {
                throw new IllegalArgumentException("in an empty list");
            }
        }
    }

    /**
     * The score of {@code source}'s vector in the embedding space {@code space} against {@code query}, in
     * {@code mode} (slice 4 plan §6): a {@code float8} holding a {@code float32}, computed as
     * {@code score(stored, query)} by the reference kernels. {@code null} when the entity has no vector in the space,
     * or the mode gives a zero vector no score. A similarity ranks higher-is-better, a distance lower-is-better.
     *
     * @param space  a key ({@code doc@v1}), or a base name ({@code doc}) for its default version at the snapshot
     * @param source an entity source of a type the space applies to
     * @param query  of the space's element type and dimensions
     */
    record Similarity(dev.vexelray.knowledge.api.vector.ScoreMode mode, String space, String source,
                      dev.vexelray.knowledge.api.vector.Vec query) implements Expr {
        public Similarity {
            Rel.nonNull(mode, query);
            Rel.checkSpace(space);
            Rel.checkName("source", source);
        }
    }

    /** One step of a path into a {@code json} value: an object's field, or an array's element (from 0). */
    sealed interface Step {
    }

    record Field(String name) implements Step {
        public Field {
            Rel.nonNull(name);
        }
    }

    record Index(int index) implements Step {
        public Index {
            if (index < 0) {
                throw new IllegalArgumentException("negative json index " + index);
            }
        }
    }

    /**
     * The value at a path in a {@code json} value, as {@code as}: {@code json} itself, or a scalar it holds
     * ({@code text} from a string, {@code bool}, {@code decimal} from a number). {@code null} if a step is missing or
     * the value there is not of that kind.
     */
    record JsonPath(Expr json, List<Step> path, ColumnType as) implements Expr {
        public JsonPath {
            Rel.nonNull(json, as);
            path = List.copyOf(path);
            if (as != ColumnType.JSON && as != ColumnType.TEXT && as != ColumnType.BOOL && as != ColumnType.DECIMAL) {
                throw new IllegalArgumentException("a json path read as " + as);
            }
        }
    }
}
