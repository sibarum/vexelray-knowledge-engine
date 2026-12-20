package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.DeleteRule;
import dev.vexelray.knowledge.api.EdgeDef;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Slice 3 plan §7.1: an edge type's source and target in {@code $table} format 6, rows of format 5 still read, and
 * registration refusing a change to an edge's ends.
 */
final class EdgeCatalogTest {

    static final TableDef NODE = TableDef.builder("node").column("name", ColumnType.TEXT).build();
    static final TableDef EDGE = TableDef.builder("edge")
            .column("from", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).parent().source()
            .column("to", ColumnType.ID).notNull().references("node", DeleteRule.RESTRICT).target()
            .column("w", ColumnType.FLOAT8).build();

    @Test
    void edgesRoundTripInFormat6() throws Exception {
        Catalog.Table t = new Catalog.Table(40, EDGE, List.of(41, 42), 43, List.of());
        Catalog.Table back = Catalog.decode(Catalog.encode(t));
        assertEquals(t, back);
        assertEquals(new EdgeDef("from", "to"), back.def().edge());
        assertTrue(back.def().coLocated());
        Catalog.Table plain = new Catalog.Table(50, NODE, List.of());
        assertEquals(plain, Catalog.decode(Catalog.encode(plain)));
    }

    @Test
    void format5RowsStillRead() throws Exception {
        byte[] seven = Catalog.encode(new Catalog.Table(50, NODE, List.of()));
        assertEquals(7, seven[0]);
        // Format 7 (M6) is format 6 with the owner ($owner: its length and 6 bytes) and the row security byte after.
        byte[] six = Arrays.copyOf(seven, seven.length - (1 + 6 + 1));
        six[0] = 6;
        assertEquals(NODE, Catalog.decode(six).def());
        // A table with no indexes, parent or build ends: parent, base, source, target, then the build count, each 0.
        assertTrue(Arrays.equals(new byte[5], Arrays.copyOfRange(six, six.length - 5, six.length)));
        byte[] five = Arrays.copyOf(six, six.length - 2);
        five[0] = 5;
        assertEquals(NODE, Catalog.decode(five).def());
        byte[] eight = seven.clone();
        eight[0] = 8;
        assertThrows(StoreCorruptedException.class, () -> Catalog.decode(eight));
    }

    @Test
    void edgeTablesAreChecked() {
        assertThrows(IllegalArgumentException.class, () -> TableDef.builder("e")
                .column("a", ColumnType.ID).references("node", DeleteRule.CASCADE).source()
                .column("b", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).target().build(),
                "a nullable source");
        assertThrows(IllegalArgumentException.class, () -> TableDef.builder("e")
                .column("a", ColumnType.ID).notNull().source()
                .column("b", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).target().build(),
                "a source that is not a reference");
        assertThrows(IllegalArgumentException.class, () -> TableDef.builder("e")
                .column("a", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).source().target().build(),
                "one column both ends");
        assertThrows(IllegalStateException.class, () -> TableDef.builder("e")
                .column("a", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).source().build(),
                "a source without a target");
        assertThrows(IllegalArgumentException.class, () -> TableDef.builder("e")
                .column("a", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).source()
                .column("b", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).target()
                .extensionOf("node").build(), "an extension");
        assertTrue(EDGE.withIndex(new dev.vexelray.knowledge.api.IndexDef("w", List.of("w"), false)).isEdge(),
                "a schema change keeps the ends");
    }

    @Test
    void registrationRefusesChangingAnEdgesEnds() {
        TableDef stored = TableDef.builder("link")
                .column("from", ColumnType.ID).notNull().references("node", DeleteRule.CASCADE).source()
                .column("to", ColumnType.ID).notNull().references("node", DeleteRule.RESTRICT).target()
                .column("x", ColumnType.INT4).build();
        TableDef swapped = new TableDef("link", stored.columns(), stored.indexes(), stored.references(),
                stored.checks(), null, null, new EdgeDef("to", "from"));
        TableDef plain = new TableDef("link", stored.columns(), stored.indexes(), stored.references(),
                stored.checks());
        for (TableDef changed : List.of(swapped, plain)) {
            List<String> problems = new ArrayList<>();
            Registration.merge(stored, changed, problems);
            assertEquals(1, problems.size(), problems.toString());
            assertTrue(problems.getFirst().startsWith("link: edge "), problems.toString());
        }
        List<String> none = new ArrayList<>();
        TableDef grown = stored.withColumn("y", ColumnType.INT4);
        assertEquals(grown, Registration.merge(stored, grown, none), "a compatible change keeps the ends");
        assertEquals(List.of(), none);
    }
}
