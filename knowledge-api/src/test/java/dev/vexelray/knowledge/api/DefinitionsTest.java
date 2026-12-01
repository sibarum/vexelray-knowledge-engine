package dev.vexelray.knowledge.api;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The api's value rules: IDs' fields and order, what each type accepts, and table definitions. */
final class DefinitionsTest {

    @Test
    void idFieldsRoundTripAtFullWidth() {
        Random r = new Random(51);
        for (int i = 0; i < 50_000; i++) {
            long ts = r.nextLong() >>> 16;
            int cls = r.nextInt(0x10000);
            int gen = r.nextInt();
            int seq = r.nextInt();
            Id id = Id.of(ts, cls, gen, seq);
            assertEquals(ts, id.timestampMillis());
            assertEquals(cls, id.classifier());
            assertEquals(gen, id.generator());
            assertEquals(seq, id.sequence());
            assertEquals((gen >>> 16) == 0 && (seq >>> 16) == 0, id.fitsIn96Bits());
        }
    }

    /** Field order: timestamp, classifier, then the generator's and sequence's low halves, then their high halves. */
    @Test
    void idOrderIsFieldOrder() {
        Random r = new Random(52);
        for (int i = 0; i < 50_000; i++) {
            Id a = Id.of(r.nextLong(3), r.nextInt(3), r.nextInt(3) << (r.nextBoolean() ? 0 : 16),
                    r.nextInt(3) << (r.nextBoolean() ? 0 : 16));
            Id b = Id.of(r.nextLong(3), r.nextInt(3), r.nextInt(3) << (r.nextBoolean() ? 0 : 16),
                    r.nextInt(3) << (r.nextBoolean() ? 0 : 16));
            int expected = Long.compare(a.timestampMillis(), b.timestampMillis());
            for (int[] f : new int[][] {{a.classifier(), b.classifier()},
                    {a.generator() & 0xFFFF, b.generator() & 0xFFFF}, {a.sequence() & 0xFFFF, b.sequence() & 0xFFFF},
                    {a.generator() >>> 16, b.generator() >>> 16}, {a.sequence() >>> 16, b.sequence() >>> 16}}) {
                expected = expected != 0 ? expected : Integer.compare(f[0], f[1]);
            }
            assertEquals(Integer.signum(expected), Integer.signum(a.compareTo(b)), a + " vs " + b);
        }
    }

    @Test
    void idRangesAndText() {
        assertThrows(IllegalArgumentException.class, () -> Id.of(-1, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> Id.of(Id.MAX_TIMESTAMP + 1, 0, 0, 0));
        assertThrows(IllegalArgumentException.class, () -> Id.of(0, 0x10000, 0, 0));
        assertEquals(24, Id.of(1, 2, 3, 4).toString().length());
        assertEquals(32, Id.of(1, 2, 0x10000, 4).toString().length());
        assertTrue(Id.of(0, 0, 0, 0).compareTo(new Id(0, -1)) < 0, "unsigned");
    }

    @Test
    void typesAcceptOnlyTheirValues() {
        Object[] samples = {true, 1, 1L, 1.0, "s", new byte[0], new UUID(1, 2), Instant.EPOCH, Id.of(1, 1, 1, 1)};
        ColumnType[] types = ColumnType.values();
        for (int t = 0; t < types.length; t++) {
            for (int s = 0; s < samples.length; s++) {
                final Object sample = samples[s];
                final ColumnType type = types[t];
                if (t == s) {
                    assertEquals(sample, type.check(sample));
                } else {
                    assertThrows(IllegalArgumentException.class, () -> type.check(sample), type + " took " + sample);
                }
            }
            assertEquals(null, types[t].check(null));
            assertEquals(types[t], ColumnType.ofCode(types[t].code()));
        }
        assertThrows(IllegalArgumentException.class, () -> ColumnType.TEXT.check("a\uD800"), "unpaired high");
        assertThrows(IllegalArgumentException.class, () -> ColumnType.TEXT.check("\uDC00a"), "unpaired low");
        ColumnType.TEXT.check("😀");
        assertThrows(IllegalArgumentException.class, () -> ColumnType.TIMESTAMP.check(Instant.ofEpochSecond(0, 500)));
        assertThrows(IllegalArgumentException.class, () -> ColumnType.TIMESTAMP.check(Instant.MAX));
        assertThrows(IllegalArgumentException.class, () -> ColumnType.ID.check(Id.of(1, 1, 0x10000, 1)));
        assertThrows(IllegalArgumentException.class, () -> ColumnType.ofCode(12), "12 is unused: arrays took 128 + n");
    }

    @Test
    void timestampMicrosRoundTripIncludingBeforeTheEpoch() {
        Random r = new Random(53);
        for (long micros : new long[] {Long.MIN_VALUE, -1_000_001, -1, 0, 1, Long.MAX_VALUE, r.nextLong()}) {
            Instant i = ColumnType.fromMicros(micros);
            assertEquals(micros, ColumnType.toMicros(i));
            ColumnType.TIMESTAMP.check(i);
        }
    }

    @Test
    void tablesAreBuiltAndChecked() {
        TableDef person = TableDef.builder("person")
                .column("name", ColumnType.TEXT).notNull()
                .column("email", ColumnType.TEXT)
                .uniqueIndex("person_email", "email")
                .build();
        assertEquals(List.of(ColumnType.TEXT, ColumnType.TEXT), person.types());
        assertTrue(person.columns().getFirst().notNull());
        assertEquals(1, person.columnIndex("email"));
        person.check(Row.of("Ada", null));
        assertThrows(IllegalArgumentException.class, () -> person.check(Row.of(null, "a@b")), "NOT NULL");
        assertThrows(IllegalArgumentException.class, () -> person.check(Row.of("Ada")), "too few values");
        assertThrows(IllegalArgumentException.class, () -> person.check(Row.of("Ada", 1)), "wrong type");

        TableDef wider = person.withColumn("born", ColumnType.TIMESTAMP);
        assertEquals(3, wider.columns().size());
        assertFalse(wider.columns().get(2).notNull());

        assertThrows(IllegalArgumentException.class, () -> TableDef.builder("t").build(), "no columns");
        assertThrows(IllegalArgumentException.class,
                () -> TableDef.builder("t").column("a", ColumnType.INT4).column("a", ColumnType.INT4).build());
        assertThrows(IllegalArgumentException.class,
                () -> TableDef.builder("t").column("a", ColumnType.INT4).index("i", "b").build(), "unknown column");
        assertThrows(IllegalArgumentException.class,
                () -> TableDef.builder("t").column("a", ColumnType.INT4).index("i", "a", "a").build());
        for (String bad : new String[] {"", "1a", "a-b", "a b", "é", "x".repeat(129), "$", "$Table", "$a-b",
                "$" + "x".repeat(400)}) {
            assertThrows(IllegalArgumentException.class, () -> TableDef.builder(bad), bad);
        }
        // A system table's name (slice 4 plan §7.2): only the engine makes one, which its DDL and registration enforce.
        assertTrue(TableDef.builder("$vec:doc@v1:chunk").column("a", ColumnType.INT4).build().isSystem());
        assertFalse(TableDef.builder("vec").column("a", ColumnType.INT4).build().isSystem());
        assertThrows(IllegalArgumentException.class, () -> TableDef.builder("t").column("a", ColumnType.ID)
                .references("$vec:doc@v1:chunk", DeleteRule.CASCADE).build(), "a reference names no system table");
    }

    @Test
    void rowsAreImmutableAndCompareBytesByContent() {
        byte[] b = {1, 2};
        Row row = Row.of(b, "x");
        b[0] = 9;
        ((byte[]) row.get(0))[1] = 9;
        assertEquals(Row.of(new byte[] {1, 2}, "x"), row);
        assertEquals(Row.of(new byte[] {1, 2}, "x").hashCode(), row.hashCode());
        assertNotEquals(Row.of(new byte[] {1, 3}, "x"), row);
    }
}
