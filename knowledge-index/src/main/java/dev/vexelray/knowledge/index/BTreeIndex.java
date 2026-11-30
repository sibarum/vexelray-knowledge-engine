package dev.vexelray.knowledge.index;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.KeyRange;
import dev.vexelray.knowledge.api.Row;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.storage.log.CommitRecord;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The B-tree secondary index (slice 1 plan §7.6), stored as versioned entries in the shard's version store, whose
 * sorted segments and memtables are the tree. An entry's key is the indexed columns' values encoded in order
 * (§7.1), then the row's entity ID; its value is empty. Entries are versioned exactly like rows, with a tombstone
 * when an update moves a row's entry, so an index read at S is exact, with no recheck against the row.
 *
 * <p>The row's ID in the key makes every entry distinct, so two rows with equal values never conflict on an entry,
 * and a scan of equal values returns rows in ID order. A unique index is checked at commit ({@link UniqueCheck});
 * rows with a {@code null} in any indexed column are exempt, as in SQL.
 */
public final class BTreeIndex implements SecondaryIndex {

    /** The plugin. */
    public static final IndexPlugin PLUGIN = new IndexPlugin() {
        @Override
        public String kind() {
            return "btree";
        }

        @Override
        public SecondaryIndex create(int objectId, IndexDef def, TableDef table, Supplier<Timestamp> watermark) {
            return new BTreeIndex(objectId, def, table, watermark);
        }
    };

    private static final byte[] PRESENT = new byte[0];
    private static final List<ColumnType> ID = List.of(ColumnType.ID);

    private final int objectId;
    private final IndexDef def;
    private final int[] positions;
    private final List<ColumnType> types;
    private final Supplier<Timestamp> watermark;

    private BTreeIndex(int objectId, IndexDef def, TableDef table, Supplier<Timestamp> watermark) {
        this.objectId = objectId;
        this.def = def;
        this.positions = def.columns().stream().mapToInt(table::columnIndex).toArray();
        this.types = Arrays.stream(positions).mapToObj(p -> table.columns().get(p).type()).toList();
        this.watermark = watermark;
    }

    @Override
    public int objectId() {
        return objectId;
    }

    @Override
    public IndexDef def() {
        return def;
    }

    /** The indexed values of {@code row}, in index order. */
    private List<Object> values(Row row) {
        List<Object> out = new ArrayList<>(positions.length);
        for (int p : positions) {
            out.add(row.get(p));
        }
        return out;
    }

    private byte[] entry(Id id, Row row) {
        ByteWriter out = new ByteWriter();
        out.writeBytes(Keys.encode(types, values(row)));
        out.writeBytes(Keys.encode(ID, List.of(id)));
        return out.toByteArray();
    }

    @Override
    public List<CommitRecord.Write> changes(Id id, Row before, Row after) {
        byte[] old = before == null ? null : entry(id, before);
        byte[] now = after == null ? null : entry(id, after);
        if (old != null && now != null && Arrays.equals(old, now)) {
            return List.of();
        }
        List<CommitRecord.Write> out = new ArrayList<>(2);
        if (old != null) {
            out.add(CommitRecord.Write.delete(objectId, old));
        }
        if (now != null) {
            out.add(new CommitRecord.Write(objectId, now, PRESENT));
        }
        return out;
    }

    @Override
    public Optional<UniqueCheck> uniqueCheck(Id id, Row after) {
        if (!def.unique() || after == null) {
            return Optional.empty();
        }
        List<Object> values = values(after);
        if (values.contains(null)) {
            return Optional.empty();
        }
        return Optional.of(new UniqueCheck(objectId, Keys.encode(types, values), entry(id, after),
                "unique index " + def.name() + " " + values));
    }

    @Override
    public Bounds bounds(KeyRange range) {
        return switch (range) {
            case KeyRange.All a -> new Bounds(new byte[0], null);
            case KeyRange.Equal(List<Object> values) -> prefix(Keys.encode(leading(values.size()), values));
            case KeyRange.Between(List<?> from, List<?> to) ->
                    new Bounds(Keys.encode(leading(from.size()), from), Keys.encode(leading(to.size()), to));
            case KeyRange.Range(List<?> from, boolean fromIn, List<?> to, boolean toIn) -> {
                byte[] lo = from == null ? new byte[0] : Keys.encode(leading(from.size()), from);
                if (from != null && !fromIn) {
                    byte[] after = Keys.prefixEnd(lo);
                    lo = after == null ? lo : after;
                }
                byte[] hi = to == null ? null : Keys.encode(leading(to.size()), to);
                yield new Bounds(lo, hi == null || !toIn ? hi : Keys.prefixEnd(hi));
            }
            case KeyRange.TextPrefix(String p) -> {
                if (types.getFirst() != ColumnType.TEXT) {
                    throw new IllegalArgumentException("index " + def.name() + " does not begin with a text column");
                }
                yield prefix(Keys.textPrefix(p));
            }
        };
    }

    private List<ColumnType> leading(int n) {
        if (n > types.size()) {
            throw new IllegalArgumentException("index " + def.name() + " has " + types.size() + " columns, not " + n);
        }
        return types.subList(0, n);
    }

    private static Bounds prefix(byte[] p) {
        return new Bounds(p, Keys.prefixEnd(p));
    }

    @Override
    public Id id(byte[] entryKey) {
        List<Object> parts = Keys.decode(entryKey);
        if (parts.size() != types.size() + 1 || !(parts.getLast() instanceof Id id)) {
            throw new MalformedException("not an entry of index " + def.name());
        }
        return id;
    }

    @Override
    public long cost(KeyRange range) {
        return switch (range) {
            case KeyRange.Equal(List<Object> values) when def.unique() && values.size() == types.size() -> 1;
            case KeyRange.Equal e -> 10;
            case KeyRange.TextPrefix p -> 20;
            case KeyRange.Range r when r.from() != null && r.to() != null -> 50;
            case KeyRange.Range r -> 200;
            case KeyRange.Between b -> 100;
            case KeyRange.All a -> 1_000;
        };
    }

    @Override
    public Timestamp watermark() {
        return watermark.get();
    }

    @Override
    public List<CommitRecord.Write> rebuild(Iterator<Map.Entry<Id, Row>> rows) {
        List<CommitRecord.Write> out = new ArrayList<>();
        while (rows.hasNext()) {
            Map.Entry<Id, Row> r = rows.next();
            out.add(new CommitRecord.Write(objectId, entry(r.getKey(), r.getValue()), PRESENT));
        }
        out.sort((a, b) -> Arrays.compareUnsigned(a.key(), b.key()));
        return out;
    }
}
