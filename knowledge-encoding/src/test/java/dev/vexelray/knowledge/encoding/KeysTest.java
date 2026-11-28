package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Slice 1 plan §8.1: encoded order is value order, for every type and for composite keys; the prefix property. */
final class KeysTest {

    static final int RUNS = 20_000;

    @Test
    void encodedOrderIsValueOrderForEveryType() {
        Random r = new Random(1);
        for (ColumnType t : Values.TYPES) {
            for (int i = 0; i < RUNS; i++) {
                Object a = Values.random(t, r);
                Object b = Values.random(t, r);
                byte[] x = Keys.encode(List.of(t), Arrays.asList(a));
                byte[] y = Keys.encode(List.of(t), Arrays.asList(b));
                String where = t + ": " + show(a) + " vs " + show(b);
                assertEquals(Integer.signum(Values.compare(t, a, b)), Integer.signum(Keys.compare(x, y)), where);
                assertEquals(Values.compare(t, a, b) == 0, Arrays.equals(x, y), "one encoding per value: " + where);
            }
        }
    }

    @Test
    void everyPartDecodesToItsValue() {
        Random r = new Random(2);
        for (int i = 0; i < RUNS; i++) {
            List<ColumnType> types = Values.randomTypes(r, 0, 5);
            List<Object> values = Values.randomValues(types, r);
            List<Object> back = Keys.decode(Keys.encode(types, values));
            assertEquals(values.size(), back.size());
            for (int k = 0; k < values.size(); k++) {
                assertTrue(Values.same(values.get(k), back.get(k)), show(values.get(k)) + " came back " + show(back.get(k)));
            }
        }
    }

    @Test
    void compositeKeysOrderPartByPartWithAProperPrefixFirst() {
        Random r = new Random(3);
        for (int i = 0; i < RUNS; i++) {
            List<ColumnType> types = Values.randomTypes(r, 1, 4);
            List<Object> a = Values.randomValues(types, r).subList(0, 1 + r.nextInt(types.size()));
            List<Object> b = Values.randomValues(types, r).subList(0, 1 + r.nextInt(types.size()));
            if (r.nextBoolean()) {                       // share a leading part often, so later parts decide
                b.set(0, a.get(0));
            }
            byte[] x = Keys.encode(types.subList(0, a.size()), a);
            byte[] y = Keys.encode(types.subList(0, b.size()), b);
            assertEquals(Integer.signum(Values.compare(types, a, b)), Integer.signum(Keys.compare(x, y)),
                    types + ": " + show(a) + " vs " + show(b));
        }
    }

    @Test
    void theFirstPartsOfAKeyEncodeToAPrefixOfIt() {
        Random r = new Random(4);
        for (int i = 0; i < RUNS; i++) {
            List<ColumnType> types = Values.randomTypes(r, 1, 5);
            List<Object> values = Values.randomValues(types, r);
            byte[] whole = Keys.encode(types, values);
            for (int m = 0; m <= types.size(); m++) {
                byte[] prefix = Keys.encode(types.subList(0, m), values.subList(0, m));
                assertTrue(Keys.startsWith(whole, prefix), show(values) + " first " + m);
            }
        }
    }

    /** The range a prefix starts holds exactly the keys extending it, and nothing else. */
    @Test
    void thePrefixRangeHoldsExactlyTheKeysExtendingIt() {
        Random r = new Random(5);
        int extending = 0;
        for (int i = 0; i < RUNS * 5; i++) {
            List<ColumnType> types = Values.randomTypes(r, 1, 4);
            List<Object> key = Values.randomValues(types, r);
            int m = r.nextInt(types.size() + 1);
            List<Object> prefix = Values.randomValues(types.subList(0, m), r);
            for (int k = 0; k < m; k++) {               // make the prefix match often, and differ by one part often
                if (r.nextInt(3) > 0) {
                    prefix.set(k, key.get(k));
                }
            }
            byte[] k = Keys.encode(types, key);
            byte[] p = Keys.encode(types.subList(0, m), prefix);
            byte[] end = Keys.prefixEnd(p);
            boolean extends_ = Values.compare(types, key.subList(0, m), prefix) == 0;
            boolean inRange = Keys.compare(k, p) >= 0 && (end == null || Keys.compare(k, end) < 0);
            String where = show(key) + " under " + show(prefix);
            assertEquals(extends_, Keys.startsWith(k, p), where);
            assertEquals(extends_, inRange, where);
            extending += extends_ ? 1 : 0;
        }
        assertTrue(extending > RUNS, "too few keys extended their prefix to test much: " + extending);
    }

    @Test
    void textWithZeroBytesEmptyAndNullOrderAsValues() {
        List<ColumnType> text = List.of(ColumnType.TEXT, ColumnType.INT4);
        byte[] nul = Keys.encode(text, Arrays.asList(null, 5));
        byte[] empty = Keys.encode(text, Arrays.asList("", 5));
        byte[] zero = Keys.encode(text, Arrays.asList("\0", 5));
        byte[] a = Keys.encode(text, Arrays.asList("a", 5));
        byte[] aZero = Keys.encode(text, Arrays.asList("a\0", 5));
        byte[] aOne = Keys.encode(text, Arrays.asList("a\u0001", 5));
        List<byte[]> ordered = List.of(nul, empty, zero, a, aZero, aOne);
        for (int i = 0; i + 1 < ordered.size(); i++) {
            assertTrue(Keys.compare(ordered.get(i), ordered.get(i + 1)) < 0, "position " + i);
        }
        assertFalse(Keys.startsWith(aZero, Keys.encode(List.of(ColumnType.TEXT), List.of("a"))),
                "\"a\\0\" does not extend \"a\"");
        assertArrayEquals(new byte[] {(byte) ColumnType.TEXT.code(), 'a', 0x00, (byte) 0xFF, 0x00, 0x01},
                Keys.encode(List.of(ColumnType.TEXT), List.of("a\0")));
    }

    /** A hierarchy (architecture.md §3.3): a parent's key is a prefix of its children's, and its subtree is one range. */
    @Test
    void aSubtreeIsOneRange() {
        Id customer = Id.of(1000, 1, 1, 1);
        Id next = Id.of(1000, 1, 1, 2);
        List<ColumnType> one = List.of(ColumnType.ID);
        List<ColumnType> two = List.of(ColumnType.ID, ColumnType.ID);
        List<ColumnType> three = List.of(ColumnType.ID, ColumnType.ID, ColumnType.ID);
        byte[] parent = Keys.encode(one, List.of(customer));
        byte[] order = Keys.encode(two, List.of(customer, Id.of(2000, 2, 1, 7)));
        byte[] line = Keys.encode(three, List.of(customer, Id.of(2000, 2, 1, 7), Id.of(3000, 3, 1, 3)));
        byte[] other = Keys.encode(two, List.of(next, Id.of(0, 2, 0, 0)));
        byte[] end = Keys.prefixEnd(parent);
        for (byte[] inside : List.of(parent, order, line)) {
            assertTrue(Keys.compare(inside, parent) >= 0 && Keys.compare(inside, end) < 0);
        }
        assertTrue(Keys.compare(other, end) >= 0, "the next customer's subtree is outside");
        assertEquals(List.of(customer, Id.of(2000, 2, 1, 7)), Keys.decode(order));
    }

    @Test
    void floatsOrderAsDoubleCompare() {
        double[] ordered = {Double.NEGATIVE_INFINITY, -Double.MAX_VALUE, -1.5, -Double.MIN_VALUE, -0.0, 0.0,
                Double.MIN_VALUE, 1.5, Double.MAX_VALUE, Double.POSITIVE_INFINITY, Double.NaN};
        for (int i = 0; i + 1 < ordered.length; i++) {
            byte[] x = Keys.encode(List.of(ColumnType.FLOAT8), List.of(ordered[i]));
            byte[] y = Keys.encode(List.of(ColumnType.FLOAT8), List.of(ordered[i + 1]));
            assertTrue(Keys.compare(x, y) < 0, ordered[i] + " < " + ordered[i + 1]);
        }
        byte[] nan = Keys.encode(List.of(ColumnType.FLOAT8), List.of(Double.NaN));
        byte[] otherNan = Keys.encode(List.of(ColumnType.FLOAT8), List.of(Double.longBitsToDouble(0x7FF0_0000_0000_0001L)));
        assertArrayEquals(nan, otherNan, "one NaN");
    }

    @Test
    void timestampsAreMicrosecondsAndChronological() {
        Instant before = Instant.parse("1969-12-31T23:59:59.999999Z");
        Instant epoch = Instant.EPOCH;
        byte[] x = Keys.encode(List.of(ColumnType.TIMESTAMP), List.of(before));
        byte[] y = Keys.encode(List.of(ColumnType.TIMESTAMP), List.of(epoch));
        assertTrue(Keys.compare(x, y) < 0);
        assertEquals(List.of(before), Keys.decode(x));
        assertThrows(IllegalArgumentException.class,
                () -> Keys.encode(List.of(ColumnType.TIMESTAMP), List.of(Instant.ofEpochSecond(0, 1))));
    }

    @Test
    void prefixEndIsTheNextPrefix() {
        assertArrayEquals(new byte[] {1, 3}, Keys.prefixEnd(new byte[] {1, 2}));
        assertArrayEquals(new byte[] {2}, Keys.prefixEnd(new byte[] {1, (byte) 0xFF, (byte) 0xFF}));
        assertNull(Keys.prefixEnd(new byte[] {(byte) 0xFF}));
        assertNull(Keys.prefixEnd(new byte[0]));
    }

    @Test
    void refusesWrongValuesAndMalformedBytes() {
        assertThrows(IllegalArgumentException.class, () -> Keys.encode(List.of(ColumnType.INT4), List.of(1L)));
        assertThrows(IllegalArgumentException.class, () -> Keys.encode(List.of(ColumnType.TEXT), List.of("\uD800")));
        assertThrows(IllegalArgumentException.class,
                () -> Keys.encode(List.of(ColumnType.ID), List.of(new Id(0, 1))), "128-bit IDs are not stored yet");
        assertThrows(MalformedException.class, () -> Keys.decode(new byte[] {99}), "unknown type code");
        assertThrows(MalformedException.class, () -> Keys.decode(new byte[] {5, 'a', 0, 7}), "bad escape");
        assertThrows(MalformedException.class, () -> Keys.decode(new byte[] {5, (byte) 0xC3, 0, 1}), "not UTF-8");
        assertThrows(MalformedException.class, () -> Keys.decode(new byte[] {1, 2}), "bool byte");
        Random r = new Random(6);
        for (int i = 0; i < 2000; i++) {                // every cut of a key is malformed or decodes to fewer parts
            List<ColumnType> types = Values.randomTypes(r, 1, 3);
            List<Object> values = Values.randomValues(types, r);
            byte[] key = Keys.encode(types, values);
            int cut = r.nextInt(key.length);
            byte[] part = Arrays.copyOf(key, cut);
            try {
                assertTrue(Keys.decode(part).size() < values.size());
            } catch (MalformedException expected) {
                // a part cut short
            }
        }
    }

    static String show(Object v) {
        if (v instanceof byte[] b) {
            return Arrays.toString(b);
        }
        if (v instanceof List<?> l) {
            return l.stream().map(KeysTest::show).toList().toString();
        }
        if (v instanceof String s) {
            return '"' + s.codePoints().mapToObj(c -> c < 0x20 || c > 0x7E ? String.format("\\u%04x", c)
                    : Character.toString(c)).reduce("", String::concat) + '"';
        }
        return String.valueOf(v);
    }
}
