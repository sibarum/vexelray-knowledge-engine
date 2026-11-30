package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Json;
import dev.vexelray.knowledge.api.Row;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slice 2 plan §8.1: the encodings of {@code decimal}, arrays and {@code json}, at their edges. */
final class Slice2EncodingTest {

    private static byte[] key(ColumnType t, Object v) {
        return Keys.encode(List.of(t), Arrays.asList(v));
    }

    @Test
    void decimalsOrderNumericallyAcrossSignsExponentsAndLengths() {
        String[] ordered = {"-1E+5", "-100", "-99.99", "-10", "-1.5", "-1", "-0.11", "-0.105", "-0.1", "-0.0001",
                "0", "0.0001", "0.1", "0.105", "0.11", "1", "1.000001", "1.5", "9", "10", "10.5", "99.99", "100",
                "1E+5"};
        for (int i = 0; i + 1 < ordered.length; i++) {
            byte[] x = key(ColumnType.DECIMAL, new BigDecimal(ordered[i]));
            byte[] y = key(ColumnType.DECIMAL, new BigDecimal(ordered[i + 1]));
            assertTrue(Keys.compare(x, y) < 0, ordered[i] + " < " + ordered[i + 1]);
        }
        BigDecimal tiny = new BigDecimal(BigInteger.ONE, Integer.MAX_VALUE);
        BigDecimal huge = new BigDecimal(BigInteger.ONE, Integer.MIN_VALUE + 1);
        assertTrue(Keys.compare(key(ColumnType.DECIMAL, BigDecimal.ZERO), key(ColumnType.DECIMAL, tiny)) < 0);
        assertTrue(Keys.compare(key(ColumnType.DECIMAL, tiny), key(ColumnType.DECIMAL, BigDecimal.ONE)) < 0);
        assertTrue(Keys.compare(key(ColumnType.DECIMAL, BigDecimal.ONE), key(ColumnType.DECIMAL, huge)) < 0);
        assertEquals(List.of(huge), Keys.decode(key(ColumnType.DECIMAL, huge)));
        assertEquals(List.of(tiny.negate()), Keys.decode(key(ColumnType.DECIMAL, tiny.negate())));
    }

    @Test
    void equalDecimalsShareAKeyButRowsKeepTheirScale() {
        for (String[] same : new String[][] {{"1", "1.0", "1.000", "1E0"}, {"0", "0.00", "0E+3", "-0.0"},
                {"120", "1.2E+2", "120.00"}, {"-0.5", "-0.50"}}) {
            byte[] first = key(ColumnType.DECIMAL, new BigDecimal(same[0]));
            for (String s : same) {
                assertArrayEquals(first, key(ColumnType.DECIMAL, new BigDecimal(s)), s);
            }
        }
        assertEquals(new BigDecimal("12E+1"), Keys.decode(key(ColumnType.DECIMAL, new BigDecimal("120.00"))).getFirst());
        List<ColumnType> types = List.of(ColumnType.DECIMAL, ColumnType.DECIMAL_ARRAY);
        Row row = Row.of(new BigDecimal("1.50"), List.of(new BigDecimal("2.000"), new BigDecimal("-0E+5")));
        Row back = RowCodec.decode(types, RowCodec.encode(types, row));
        assertEquals(row, back);
        assertEquals(2, ((BigDecimal) back.get(0)).scale(), "the row keeps 1.50's scale");
    }

    @Test
    void arraysOrderElementByElementWithAPrefixFirst() {
        List<List<Integer>> ordered = List.of(List.of(), Arrays.asList((Integer) null), Arrays.asList(null, 5),
                List.of(-1), List.of(1), List.of(1, 2), List.of(1, 2, 0), List.of(1, 3), List.of(2));
        for (int i = 0; i + 1 < ordered.size(); i++) {
            byte[] x = key(ColumnType.INT4_ARRAY, ordered.get(i));
            byte[] y = key(ColumnType.INT4_ARRAY, ordered.get(i + 1));
            assertTrue(Keys.compare(x, y) < 0, ordered.get(i) + " < " + ordered.get(i + 1));
        }
        assertTrue(Keys.compare(key(ColumnType.INT4_ARRAY, null), key(ColumnType.INT4_ARRAY, List.of())) < 0,
                "a null array before the empty one");
        List<String> texts = Arrays.asList("a\0b", "", null);
        assertEquals(List.of(texts), Keys.decode(key(ColumnType.TEXT_ARRAY, texts)));
    }

    @Test
    void jsonIsNeverAKeyAndRoundTripsInRows() {
        assertThrows(IllegalArgumentException.class, () -> key(ColumnType.JSON, Json.NULL));
        assertThrows(IllegalArgumentException.class, () -> key(ColumnType.JSON, null));
        assertThrows(MalformedException.class, () -> Keys.decode(new byte[] {(byte) ColumnType.JSON.code()}));
        Random r = new Random(41);
        for (int i = 0; i < 5000; i++) {
            Json j = Values.randomJson(r, 4);
            assertEquals(j, JsonCodec.decode(JsonCodec.encode(j)));
        }
    }

    @Test
    void malformedNewValuesAreRefused() {
        byte[] dec = key(ColumnType.DECIMAL, new BigDecimal("1.5"));
        byte[] bad = dec.clone();
        bad[bad.length - 2] = (byte) 120;                               // a digit pair above 99
        assertThrows(MalformedException.class, () -> Keys.decode(bad));
        byte[] sign = {(byte) ColumnType.DECIMAL.code(), 7};
        assertThrows(MalformedException.class, () -> Keys.decode(sign));
        byte[] trailingZero = dec.clone();
        trailingZero[trailingZero.length - 2] = 1;                       // digits "15", "00": not normalized
        byte[] withPair = Arrays.copyOf(dec, dec.length + 1);
        withPair[dec.length - 1] = 1;
        withPair[dec.length] = 0;
        assertThrows(MalformedException.class, () -> Keys.decode(withPair));
        byte[] arr = key(ColumnType.INT4_ARRAY, List.of(1));
        arr[2] = (byte) ColumnType.INT8.code();                          // an int8 inside an int4 array
        assertThrows(MalformedException.class, () -> Keys.decode(arr));
        assertThrows(MalformedException.class, () -> JsonCodec.decode(new byte[] {1, 9}), "unknown tag");
        assertThrows(MalformedException.class, () -> JsonCodec.decode(new byte[] {2, 0}), "format");
        byte[] unordered = JsonCodec.encode(Json.parse("{\"a\":1,\"b\":2}"));
        int a = indexOf(unordered, (byte) 'a');
        unordered[a] = 'c';                                              // keys now c, b: out of order
        assertThrows(MalformedException.class, () -> JsonCodec.decode(unordered));
        byte[] deep = new byte[Json.MAX_DEPTH + 3];
        deep[0] = 1;
        for (int i = 1; i < deep.length - 1; i++) {
            deep[i] = 5;
        }
        assertThrows(MalformedException.class, () -> JsonCodec.decode(deep), "nesting is bounded");
        assertThrows(MalformedException.class, () -> RowCodec.decode(List.of(ColumnType.DECIMAL),
                RowCodec.encode(List.of(ColumnType.BYTES), Row.of((Object) new byte[] {1, 2}))), "a short decimal");
    }

    private static int indexOf(byte[] b, byte x) {
        for (int i = 0; i < b.length; i++) {
            if (b[i] == x) {
                return i;
            }
        }
        throw new AssertionError();
    }
}
