package dev.vexelray.knowledge.api;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slice 2 plan §7.1: {@code decimal}, arrays and {@code json} as column types. */
final class Slice2TypesTest {

    @Test
    void arrayTypesPairWithTheirElements() {
        for (ColumnType t : ColumnType.values()) {
            if (t.isArray()) {
                assertEquals(ColumnType.ARRAY_CODE_BASE + t.elementType().code(), t.code());
                assertEquals(t, ColumnType.arrayOf(t.elementType()));
                assertFalse(t.elementType().isArray());
                assertFalse(t.isFixedWidth());
            } else if (t != ColumnType.JSON) {
                assertEquals(t, ColumnType.arrayOf(t).elementType());
            }
            assertTrue(t.code() >= 1 && t.code() <= 255);
            assertEquals(t, ColumnType.ofCode(t.code()));
        }
        assertThrows(IllegalArgumentException.class, () -> ColumnType.arrayOf(ColumnType.JSON));
        assertThrows(IllegalArgumentException.class, () -> ColumnType.arrayOf(ColumnType.INT4_ARRAY));
        assertThrows(IllegalStateException.class, () -> ColumnType.INT4.elementType());
        assertFalse(ColumnType.JSON.isOrdered());
        assertEquals(1, Arrays.stream(ColumnType.values()).filter(t -> !t.isOrdered()).count(), "only json");
    }

    @Test
    void checksTheNewTypes() {
        ColumnType.DECIMAL.check(new BigDecimal("1.50"));
        ColumnType.DECIMAL.check(new BigDecimal("9".repeat(ColumnType.MAX_DECIMAL_DIGITS)));
        assertThrows(IllegalArgumentException.class,
                () -> ColumnType.DECIMAL.check(new BigDecimal("9".repeat(ColumnType.MAX_DECIMAL_DIGITS + 1))));
        assertThrows(IllegalArgumentException.class, () -> ColumnType.DECIMAL.check(1.5));
        ColumnType.INT4_ARRAY.check(Arrays.asList(1, null, 3));
        ColumnType.INT4_ARRAY.check(List.of());
        assertThrows(IllegalArgumentException.class, () -> ColumnType.INT4_ARRAY.check(List.of(1, 2L)));
        assertThrows(IllegalArgumentException.class, () -> ColumnType.INT4_ARRAY.check(new int[] {1}));
        assertThrows(IllegalArgumentException.class, () -> ColumnType.TEXT_ARRAY.check(List.of("a\uD800")));
        ColumnType.JSON.check(Json.parse("{\"a\":[1,2]}"));
        assertThrows(IllegalArgumentException.class, () -> ColumnType.JSON.check("{}"));
    }

    @Test
    void rowsCopyArraysAndTheirBytes() {
        byte[] b = {1, 2};
        List<Object> items = new ArrayList<>();
        items.add(b);
        Row row = Row.of(new Object[] {items});
        b[0] = 9;
        items.add(new byte[] {3});
        List<?> stored = (List<?>) row.get(0);
        assertEquals(1, stored.size(), "the row holds the array as it was");
        assertArrayEquals(new byte[] {1, 2}, (byte[]) stored.getFirst());
        ((byte[]) stored.getFirst())[0] = 7;
        assertArrayEquals(new byte[] {1, 2}, (byte[]) ((List<?>) row.get(0)).getFirst(), "elements are copied out");
        @SuppressWarnings("unchecked")
        List<Object> out = (List<Object>) row.get(0);
        assertThrows(UnsupportedOperationException.class, () -> out.add(1));
    }

    @Test
    void tablesRefuseIndexesOverJson() {
        assertThrows(IllegalArgumentException.class, () -> TableDef.builder("t")
                .column("doc", ColumnType.JSON).index("t_doc", "doc").build());
        TableDef.builder("t").column("tags", ColumnType.TEXT_ARRAY).column("price", ColumnType.DECIMAL)
                .index("t_tags", "tags").index("t_price", "price").build();
    }

    @Test
    void jsonIsCanonical() {
        assertEquals(Json.parse("{\"b\":1,\"a\":[true,null,\"x\"]}"), Json.parse(" { \"a\" : [ true , null , \"x\" ] , \"b\" : 1.0 } "));
        assertEquals("{\"a\":[true,null,\"x\"],\"b\":1}", Json.parse("{\"b\":1.00,\"a\":[true,null,\"x\"]}").toString());
        assertEquals(Json.of(100), Json.parse("1e2"));
        assertEquals(Json.of(0), Json.parse("-0.0"));
        assertNotEquals(Json.of("1"), Json.of(1));
        assertEquals("\"a\\\"\\\\\\n\\u0001😀\"", Json.of("a\"\\\n\u0001😀").toString());
        assertEquals(Json.of("😀é"), Json.parse("\"\\ud83d\\ude00\\u00e9\""));
        Json round = Json.parse("{\"z\":{\"y\":[1,2.5,-3e-7]},\"\":\"\",\"é\":false}");
        assertEquals(round, Json.parse(round.toString()));
        Map<String, Json> fields = ((Json.Obj) round).fields();
        assertEquals(List.of("", "z", "é"), List.copyOf(fields.keySet()), "code point order");
    }

    @Test
    void jsonRefusesBadText() {
        for (String bad : new String[] {"", "{", "[1,]", "{\"a\":1,\"a\":2}", "01", "1.", ".5", "+1", "\"\\x\"",
                "\"\u0001\"", "\"\\ud800\"", "nul", "[1] 2", "{a:1}", "'a'"}) {
            assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad);
        }
        String deep = "[".repeat(Json.MAX_DEPTH) + "]".repeat(Json.MAX_DEPTH);
        assertEquals(Json.MAX_DEPTH, Json.parse(deep).depth());
        assertThrows(IllegalArgumentException.class,
                () -> Json.parse("[" + deep + "]"), "deeper than the limit");
    }
}
