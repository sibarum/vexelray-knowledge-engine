package dev.vexelray.knowledge.expr;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Json;
import dev.vexelray.knowledge.encoding.Keys;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slice 2 plan §8.1: expressions type and evaluate as {@code Expr} specifies. */
final class CompilerTest {

    /** A row of one source: columns named by their type, as {@code int4}, {@code text} and so on, plus extras. */
    static final Map<String, ColumnType> TYPES = new HashMap<>();

    static {
        for (ColumnType t : ColumnType.values()) {
            TYPES.put(IrText.typeName(t), t);
        }
        TYPES.put("age", ColumnType.INT4);
        TYPES.put("n", ColumnType.INT4);
        TYPES.put("big", ColumnType.INT8);
        TYPES.put("price", ColumnType.DECIMAL);
        TYPES.put("x", ColumnType.FLOAT8);
        TYPES.put("name", ColumnType.TEXT);
        TYPES.put("doc", ColumnType.JSON);
        TYPES.put("ok", ColumnType.BOOL);
    }

    static final Scope SCOPE = (source, column) -> {
        ColumnType t = source.isEmpty() ? TYPES.get(column) : null;
        if (t == null) {
            throw new ExprException("no column " + source + "." + column);
        }
        return t;
    };

    static Compiled compile(String text) {
        return Compiler.compile(IrText.parseExpr(text), SCOPE);
    }

    static Object eval(String text, Object... namesAndValues) {
        Map<String, Object> row = new HashMap<>();
        for (int i = 0; i < namesAndValues.length; i += 2) {
            row.put((String) namesAndValues[i], namesAndValues[i + 1]);
        }
        return compile(text).eval((s, c) -> row.get(c));
    }

    @Test
    void typesFollowPromotion() {
        assertEquals(ColumnType.INT4, compile("(+ age 1)").type());
        assertEquals(ColumnType.INT8, compile("(+ age big)").type());
        assertEquals(ColumnType.DECIMAL, compile("(* big price)").type());
        assertEquals(ColumnType.FLOAT8, compile("(- x big)").type());
        assertEquals(ColumnType.BOOL, compile("(and (>= age 18) (is-null name))").type());
        assertEquals(ColumnType.DECIMAL, compile("(get doc decimal \"price\")").type());
        assertEquals(ColumnType.INT8, compile("(cast price int8)").type());
        for (String bad : new String[] {"(+ x price)", "(< x price)", "(+ name 1)", "(and age ok)", "(not 1)",
                "(< doc doc)", "(= name 1)", "(starts-with name 1)", "(get name text)", "(cast name int4)",
                "(cast age text)", "nosuch", "(in age \"a\")", "(neg ok)", "(< int4_array text_array)"}) {
            assertThrows(ExprException.class, () -> compile(bad), bad);
        }
        compile("(= doc (json \"{}\"))");
        compile("(< int4_array (int4_array 1 2))");
    }

    @Test
    void logicIsThreeValued() {
        Boolean[] values = {true, false, null};
        for (Boolean a : values) {
            for (Boolean b : values) {
                Object and = eval("(and bool ok)", "bool", a, "ok", b);
                Object or = eval("(or bool ok)", "bool", a, "ok", b);
                Boolean wantAnd = Boolean.FALSE.equals(a) || Boolean.FALSE.equals(b) ? Boolean.FALSE
                        : a == null || b == null ? null : Boolean.TRUE;
                Boolean wantOr = Boolean.TRUE.equals(a) || Boolean.TRUE.equals(b) ? Boolean.TRUE
                        : a == null || b == null ? null : Boolean.FALSE;
                assertEquals(wantAnd, and, a + " and " + b);
                assertEquals(wantOr, or, a + " or " + b);
            }
            assertEquals(a == null ? null : !a, eval("(not bool)", "bool", a));
        }
        assertNull(eval("(= age 1)", "age", null));
        assertEquals(true, eval("(is-null age)", "age", null));
        assertEquals(true, eval("(in age 1 (null int4) 3)", "age", 3));
        assertNull(eval("(in age 1 (null int4))", "age", 3));
        assertEquals(false, eval("(in age 1 2)", "age", 3));
        Compiled check = compile("(>= age 18)");
        assertFalse(check.violated((s, c) -> null), "an unknown check passes");
        assertFalse(check.holds((s, c) -> null), "an unknown filter drops the row");
    }

    @Test
    void arithmeticIsExactOrAnError() {
        assertEquals(7, eval("(+ age 2)", "age", 5));
        assertEquals(-2, eval("(/ -7 3)"), "integer division truncates");
        assertEquals(-1, eval("(% -7 3)"));
        assertEquals(5_000_000_005L, eval("(+ big 5)", "big", 5_000_000_000L));
        assertEquals(new BigDecimal("3.00"), eval("(* 2 1.50)"));
        assertEquals(new BigDecimal("0.3333333333333333333333333333333333"), eval("(/ 1.0 3)"));
        assertEquals(0.5, eval("(/ x 2)", "x", 1.0));
        for (String bad : new String[] {"(+ 2147483647 1)", "(neg (- (- 0 2147483647) 1))", "(/ 1 0)", "(% 1 0)",
                "(/ 1.5 0)", "(* (int8 9223372036854775807) 2)", "(/ (float8 1.0) (float8 -0.0))",
                "(cast 1.5 int4)", "(cast (int8 3000000000) int4)", "(cast (float8 NaN) decimal)",
                "(cast (float8 1e300) int8)", "(/ (- (- 0 2147483647) 1) -1)"}) {
            assertThrows(EvalException.class, () -> eval(bad), bad);
        }
        assertEquals(2147483647, eval("(neg (- 0 2147483647))"));
        assertEquals(3, eval("(cast 3.000 int4)"));
        assertEquals(new BigDecimal("0.5"), eval("(cast (float8 0.5) decimal)"));
    }

    @Test
    void comparisonIsTheValueOrder() {
        assertEquals(true, eval("(= 1.0 1.00)"));
        assertEquals(true, eval("(= age price)", "age", 2, "price", new BigDecimal("2.0")));
        assertEquals(true, eval("(< (float8 -0.0) (float8 0.0))"), "as Double.compare");
        assertEquals(true, eval("(= (float8 NaN) (float8 NaN))"));
        assertEquals(true, eval("(< \"￿\" \"😀\")"), "by code point, not UTF-16");
        assertEquals(true, eval("(< (int4_array 1) (int4_array 1 0))"));
        assertEquals(true, eval("(= doc (json \"{\\\"b\\\":1,\\\"a\\\":2}\"))", "doc", Json.parse("{\"a\":2,\"b\":1.0}")));
        assertEquals(true, eval("(starts-with name \"ab\")", "name", "abc"));
        assertEquals("x", eval("(get doc text \"a\" 1 \"b\")", "doc", Json.parse("{\"a\":[0,{\"b\":\"x\"}]}")));
        assertNull(eval("(get doc text \"a\" 5)", "doc", Json.parse("{\"a\":[0]}")));
        assertNull(eval("(get doc decimal \"a\")", "doc", Json.parse("{\"a\":\"1\"}")));
        assertEquals(Json.NULL, eval("(get doc json \"a\")", "doc", Json.parse("{\"a\":null}")));
    }

    /** The order expressions compare by is the order the key encoding preserves, so filters agree with indexes. */
    @Test
    void valueOrderAgreesWithKeys() {
        Random r = new Random(21);
        for (ColumnType t : ColumnType.values()) {
            if (!t.isOrdered()) {
                continue;
            }
            for (int i = 0; i < 3000; i++) {
                Object a = IrGen.value(t, r);
                Object b = r.nextInt(4) == 0 ? a : IrGen.value(t, r);
                int byKeys = Integer.signum(Keys.compare(Keys.encode(List.of(t), Arrays.asList(a)),
                        Keys.encode(List.of(t), Arrays.asList(b))));
                assertEquals(byKeys, Integer.signum(ValueOrder.compare(t, a, b)), t + ": " + a + " vs " + b);
            }
        }
        assertThrows(IllegalArgumentException.class, () -> ValueOrder.compare(ColumnType.JSON, Json.NULL, Json.NULL));
        assertTrue(ValueOrder.equal(ColumnType.JSON, Json.of(1), Json.parse("1.0")));
    }
}
