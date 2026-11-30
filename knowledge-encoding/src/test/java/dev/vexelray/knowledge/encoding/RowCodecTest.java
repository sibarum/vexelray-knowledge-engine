package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Row;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

/** Slice 1 plan §8.1: row codec round trips, including rows written before a column was added. */
final class RowCodecTest {

    @Test
    void rowsRoundTrip() {
        Random r = new Random(21);
        for (int i = 0; i < 20_000; i++) {
            List<ColumnType> types = Values.randomRowTypes(r, 0, 20);
            Row row = Row.of(Values.randomValues(types, r));
            assertEquals(row, RowCodec.decode(types, RowCodec.encode(types, row)), types.toString());
        }
    }

    /** A row stored before columns were added reads them as null, across the null bitmap's byte boundaries too. */
    @Test
    void aRowWrittenBeforeAColumnWasAddedReadsItAsNull() {
        Random r = new Random(22);
        for (int i = 0; i < 5_000; i++) {
            List<ColumnType> before = Values.randomRowTypes(r, 1, 12);
            List<ColumnType> after = new ArrayList<>(before);
            after.addAll(Values.randomRowTypes(r, 1, 6));
            List<Object> values = Values.randomValues(before, r);
            byte[] stored = RowCodec.encode(before, Row.of(values));
            List<Object> expected = new ArrayList<>(values);
            while (expected.size() < after.size()) {
                expected.add(null);
            }
            assertEquals(Row.of(expected), RowCodec.decode(after, stored), before + " read as " + after);
        }
    }

    @Test
    void eightColumnsThenANinth() {
        List<ColumnType> eight = List.of(ColumnType.BOOL, ColumnType.INT4, ColumnType.INT8, ColumnType.FLOAT8,
                ColumnType.TEXT, ColumnType.BYTES, ColumnType.UUID, ColumnType.ID);
        Row row = Row.of(true, null, 3L, null, "x", new byte[] {0}, null, null);
        List<ColumnType> nine = new ArrayList<>(eight);
        nine.add(ColumnType.TEXT);
        Row read = RowCodec.decode(nine, RowCodec.encode(eight, row));
        assertEquals(Row.of(true, null, 3L, null, "x", new byte[] {0}, null, null, null), read);
    }

    @Test
    void everyCutOrExtensionOfARowIsMalformed() {
        Random r = new Random(23);
        for (int i = 0; i < 3_000; i++) {
            List<ColumnType> types = Values.randomRowTypes(r, 1, 10);
            byte[] bytes = RowCodec.encode(types, Row.of(Values.randomValues(types, r)));
            for (int cut = 0; cut < bytes.length; cut++) {
                byte[] part = Arrays.copyOf(bytes, cut);
                malformed(() -> RowCodec.decode(types, part), types + " cut at " + cut);
            }
            byte[] longer = Arrays.copyOf(bytes, bytes.length + 1);
            malformed(() -> RowCodec.decode(types, longer), types + " with a byte after");
        }
    }

    @Test
    void refusesWrongValuesAndForeignFormats() {
        List<ColumnType> types = List.of(ColumnType.INT4, ColumnType.TEXT);
        assertThrows(IllegalArgumentException.class, () -> RowCodec.encode(types, Row.of(1)));
        assertThrows(IllegalArgumentException.class, () -> RowCodec.encode(types, Row.of(1L, "x")));
        byte[] ok = RowCodec.encode(types, Row.of(1, "x"));
        byte[] format2 = ok.clone();
        format2[0] = 2;
        malformed(() -> RowCodec.decode(types, format2), "an unknown format");
        malformed(() -> RowCodec.decode(List.of(ColumnType.INT4), ok), "more columns than the table has");
        byte[] notUtf8 = RowCodec.encode(List.of(ColumnType.BYTES), Row.of((Object) new byte[] {(byte) 0xC3}));
        malformed(() -> RowCodec.decode(List.of(ColumnType.TEXT), notUtf8), "text that is not UTF-8");
    }

    static void malformed(Runnable decode, String what) {
        try {
            decode.run();
            fail("decoded " + what);
        } catch (MalformedException expected) {
            // the only exception decoding may throw
        }
    }
}
