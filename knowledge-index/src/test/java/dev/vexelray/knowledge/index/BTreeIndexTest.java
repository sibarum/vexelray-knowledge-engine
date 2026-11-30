package dev.vexelray.knowledge.index;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The B-tree index's entries and bounds, against the predicates they stand for. */
final class BTreeIndexTest {

    static final TableDef T = TableDef.builder("t")
            .column("name", ColumnType.TEXT)
            .column("age", ColumnType.INT4)
            .column("note", ColumnType.BYTES)
            .index("by_name_age", "name", "age")
            .uniqueIndex("by_age", "age")
            .build();

    static final SecondaryIndex NAME_AGE = BTreeIndex.PLUGIN.create(20, T.indexes().get(0), T, () -> Timestamp.ZERO);
    static final SecondaryIndex AGE = BTreeIndex.PLUGIN.create(21, T.indexes().get(1), T, () -> Timestamp.ZERO);

    static final String[] NAMES = {"", "a", "ab", "abc", "b", "a\0", "é", null};

    static Row randomRow(Random r) {
        return Row.of(NAMES[r.nextInt(NAMES.length)], r.nextInt(4) == 0 ? null : r.nextInt(5) - 2, new byte[] {1});
    }

    static Id id(int i) {
        return Id.of(1000 + i, 16, 1, i);
    }

    /** Whether row matches the range, by the values themselves. */
    static boolean matches(Row row, KeyRange range) {
        List<Object> v = Arrays.asList(row.get(0), row.get(1));
        return switch (range) {
            case KeyRange.All a -> true;
            case KeyRange.Equal(List<Object> values) -> {
                for (int i = 0; i < values.size(); i++) {
                    if (!Objects.equals(values.get(i), v.get(i))) {
                        yield false;
                    }
                }
                yield true;
            }
            case KeyRange.Between(List<?> from, List<?> to) -> compare(v, from) >= 0 && compare(v, to) < 0;
            case KeyRange.TextPrefix(String p) -> v.get(0) != null && ((String) v.get(0)).startsWith(p);
            case KeyRange.Range(List<?> from, boolean fi, List<?> to, boolean ti) ->
                    (from == null || (fi ? compare(v, from) >= 0 : compare(v, from) > 0))
                            && (to == null || (ti ? compare(v, to) <= 0 : compare(v, to) < 0));
        };
    }

    /** The first {@code bound.size()} values against a bound, nulls first, text by code point. */
    static int compare(List<Object> v, List<?> bound) {
        for (int i = 0; i < bound.size(); i++) {
            Object a = v.get(i);
            Object b = bound.get(i);
            int c;
            if (a == null || b == null) {
                c = a == null ? (b == null ? 0 : -1) : 1;
            } else if (a instanceof String s) {
                c = Arrays.compare(s.codePoints().toArray(), ((String) b).codePoints().toArray());
            } else {
                c = Integer.compare((Integer) a, (Integer) b);
            }
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }

    static KeyRange randomRange(Random r) {
        if (r.nextInt(3) == 0) {
            List<Object> from = r.nextInt(4) == 0 ? null : bound(r);
            List<Object> to = r.nextInt(4) == 0 ? null : bound(r);
            return KeyRange.range(from, r.nextBoolean(), to, r.nextBoolean());
        }
        return switch (r.nextInt(5)) {
            case 0 -> KeyRange.all();
            case 1 -> KeyRange.equal(NAMES[r.nextInt(NAMES.length)]);
            case 2 -> KeyRange.equal(NAMES[r.nextInt(NAMES.length)], r.nextInt(5) - 2);
            case 3 -> KeyRange.between(Arrays.asList(NAMES[r.nextInt(NAMES.length)]),
                    Arrays.asList(NAMES[r.nextInt(NAMES.length - 1)]));
            default -> KeyRange.prefix(NAMES[r.nextInt(NAMES.length - 1)]);
        };
    }

    /** A bound of one or both columns. */
    static List<Object> bound(Random r) {
        return r.nextBoolean() ? Arrays.asList(NAMES[r.nextInt(NAMES.length)])
                : Arrays.asList(NAMES[r.nextInt(NAMES.length)], r.nextInt(4) == 0 ? null : r.nextInt(5) - 2);
    }

    @Test
    void boundsCoverExactlyTheMatchingRows() {
        Random r = new Random(131);
        for (int run = 0; run < 300; run++) {
            Map<Id, Row> rows = new LinkedHashMap<>();
            for (int i = 0; i < 30; i++) {
                rows.put(id(i), randomRow(r));
            }
            List<CommitRecord.Write> entries = NAME_AGE.rebuild(rows.entrySet().iterator());
            for (int q = 0; q < 20; q++) {
                KeyRange range = randomRange(r);
                SecondaryIndex.Bounds b = NAME_AGE.bounds(range);
                List<Id> covered = new ArrayList<>();
                for (CommitRecord.Write e : entries) {
                    if (Arrays.compareUnsigned(e.key(), b.from()) >= 0
                            && (b.to() == null || Arrays.compareUnsigned(e.key(), b.to()) < 0)) {
                        covered.add(NAME_AGE.id(e.key()));
                    }
                }
                List<Id> expected = rows.entrySet().stream().filter(e -> matches(e.getValue(), range))
                        .map(Map.Entry::getKey).sorted().toList();
                assertEquals(expected, covered.stream().sorted().toList(), range.toString());
            }
        }
    }

    @Test
    void changesMoveAnEntryOnlyWhenItsValuesChange() {
        Id id = id(1);
        Row a = Row.of("ann", 3, new byte[] {1});
        Row sameIndexed = Row.of("ann", 3, new byte[] {2});
        Row moved = Row.of("bob", 3, new byte[] {1});
        assertEquals(1, NAME_AGE.changes(id, null, a).size(), "an insert adds an entry");
        assertTrue(NAME_AGE.changes(id, a, sameIndexed).isEmpty(), "an unindexed column changed: nothing");
        List<CommitRecord.Write> move = NAME_AGE.changes(id, a, moved);
        assertEquals(2, move.size());
        assertTrue(move.get(0).isTombstone());
        assertArrayEquals(NAME_AGE.changes(id, null, a).getFirst().key(), move.get(0).key(), "the old entry goes");
        assertEquals(id, NAME_AGE.id(move.get(1).key()));
        List<CommitRecord.Write> delete = NAME_AGE.changes(id, a, null);
        assertEquals(1, delete.size());
        assertTrue(delete.getFirst().isTombstone());
    }

    @Test
    void uniqueChecksSkipNullsAndNonUniqueIndexes() {
        assertTrue(AGE.uniqueCheck(id(1), Row.of("x", 4, null)).isPresent());
        assertFalse(AGE.uniqueCheck(id(1), Row.of("x", null, null)).isPresent(), "NULL is never equal to NULL");
        assertFalse(NAME_AGE.uniqueCheck(id(1), Row.of("x", 4, null)).isPresent(), "not unique");
        UniqueCheck u = AGE.uniqueCheck(id(1), Row.of("x", 4, null)).orElseThrow();
        assertTrue(Keys.startsWith(u.own(), u.prefix()));
        assertTrue(u.description().contains("by_age"));
    }

    @Test
    void rangesMustFitTheIndex() {
        assertThrows(IllegalArgumentException.class, () -> AGE.bounds(KeyRange.prefix("a")), "not a text column");
        assertThrows(IllegalArgumentException.class, () -> AGE.bounds(KeyRange.equal(1, 2)), "too many values");
        assertThrows(IllegalArgumentException.class, () -> NAME_AGE.bounds(KeyRange.equal(5)), "a wrong type");
        assertTrue(AGE.cost(KeyRange.equal(1)) < NAME_AGE.cost(KeyRange.equal("a")));
        assertTrue(NAME_AGE.cost(KeyRange.equal("a")) < NAME_AGE.cost(KeyRange.all()));
    }
}
