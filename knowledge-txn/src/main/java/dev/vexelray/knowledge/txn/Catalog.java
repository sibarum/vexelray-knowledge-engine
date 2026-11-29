package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.ColumnDef;
import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.encoding.ByteReader;
import dev.vexelray.knowledge.encoding.ByteWriter;
import dev.vexelray.knowledge.encoding.Keys;
import dev.vexelray.knowledge.encoding.MalformedException;
import dev.vexelray.knowledge.encoding.Varint;
import dev.vexelray.knowledge.storage.store.StoreCorruptedException;
import dev.vexelray.knowledge.storage.store.VersionStore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The catalog (slice 1 plan §7.4): the schema as rows. Each table's definition is a row of {@code $table} keyed by
 * its catalog id, which is also its object id in the store and the classifier in its rows' entity IDs; the next id
 * is the one row of {@code $sequence}. DDL commits are ordinary writes to those rows, so a schema change is a
 * transaction like any other, and the schema at snapshot S is read like any data at S.
 *
 * <p>Slice 1 keeps a table's whole definition in its {@code $table} row, rather than splitting columns and indexes
 * into {@code $column} and {@code $index}: the definition is only ever read and written whole.
 */
public final class Catalog {

    /** A table as the catalog holds it. */
    public record Table(int id, TableDef def, List<Integer> indexIds) {

        public Table {
            indexIds = List.copyOf(indexIds);
            if (indexIds.size() != def.indexes().size()) {
                throw new IllegalArgumentException("one object id per index");
            }
        }

        /** Its row in {@code $table}: what a write to the table guards against concurrent schema changes. */
        public byte[] catalogKey() {
            return Catalog.tableKey(id);
        }
    }

    /** The schema at one moment. */
    public record Schema(Map<String, Table> byName, Map<Integer, Table> byId) {

        public Optional<Table> table(String name) {
            return Optional.ofNullable(byName.get(name));
        }

        /** The table holding the index named {@code index}, and the index's position in it. */
        public Optional<Map.Entry<Table, Integer>> index(String index) {
            for (Table t : byName.values()) {
                for (int i = 0; i < t.def().indexes().size(); i++) {
                    if (t.def().indexes().get(i).name().equals(index)) {
                        return Optional.of(Map.entry(t, i));
                    }
                }
            }
            return Optional.empty();
        }
    }

    static final byte[] SEQUENCE_ROW = Keys.encode(List.of(ColumnType.INT4), List.of(0));
    /** Format 2 adds each index's object id. */
    private static final int FORMAT = 2;

    /** Decoded schemas by their version: the commit timestamp of every visible $table row, in key order. */
    private final Map<List<Timestamp>, Schema> cache = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<List<Timestamp>, Schema> e) {
            return size() > 32;
        }
    };

    /**
     * The schema at {@code at}. The caller has already waited for the applied watermark to reach {@code at}.
     */
    public Schema at(VersionStore store, Timestamp at) throws IOException {
        List<byte[]> rows = new ArrayList<>();
        List<Timestamp> version = new ArrayList<>();
        try (VersionStore.Cursor c = store.scan(SystemObjects.TABLE, new byte[0], null, at)) {
            while (c.next()) {
                rows.add(c.value());
                version.add(c.ts());
            }
        }
        synchronized (cache) {
            Schema cached = cache.get(version);
            if (cached != null) {
                return cached;
            }
        }
        Map<String, Table> byName = new HashMap<>();
        Map<Integer, Table> byId = new HashMap<>();
        for (byte[] row : rows) {
            Table t = decode(row);
            byName.put(t.def.name(), t);
            byId.put(t.id, t);
        }
        Schema s = new Schema(Map.copyOf(byName), Map.copyOf(byId));
        synchronized (cache) {
            cache.put(version, s);
        }
        return s;
    }

    /** The next catalog id, as of {@code at}. */
    public int nextId(VersionStore store, Timestamp at) throws IOException {
        byte[] row = store.get(SystemObjects.SEQUENCE, SEQUENCE_ROW, at);
        if (row == null) {
            return SystemObjects.FIRST_USER;
        }
        if (row.length != 4) {
            throw new StoreCorruptedException("the $sequence row is " + row.length + " bytes");
        }
        return (row[0] & 0xFF) << 24 | (row[1] & 0xFF) << 16 | (row[2] & 0xFF) << 8 | row[3] & 0xFF;
    }

    static byte[] sequenceValue(int next) {
        return new byte[] {(byte) (next >>> 24), (byte) (next >>> 16), (byte) (next >>> 8), (byte) next};
    }

    static byte[] tableKey(int id) {
        return Keys.encode(List.of(ColumnType.INT4), List.of(id));
    }

    /** A table's {@code $table} row. */
    static byte[] encode(Table t) {
        ByteWriter out = new ByteWriter();
        Varint.write(out, FORMAT);
        Varint.write(out, t.id);
        TableDef d = t.def;
        text(out, d.name());
        Varint.write(out, d.columns().size());
        for (ColumnDef c : d.columns()) {
            text(out, c.name());
            out.writeByte(c.type().code());
            out.writeByte(c.notNull() ? 1 : 0);
        }
        Varint.write(out, d.indexes().size());
        for (IndexDef i : d.indexes()) {
            text(out, i.name());
            out.writeByte(i.unique() ? 1 : 0);
            Varint.write(out, i.columns().size());
            for (String c : i.columns()) {
                text(out, c);
            }
        }
        for (int indexId : t.indexIds) {
            Varint.write(out, indexId);
        }
        return out.toByteArray();
    }

    static Table decode(byte[] row) throws StoreCorruptedException {
        try {
            ByteReader in = new ByteReader(row);
            long format = Varint.read(in);
            if (format != FORMAT) {
                throw new StoreCorruptedException("a $table row has format " + format);
            }
            int id = Varint.readLength(in, Integer.MAX_VALUE);
            String name = text(in);
            List<ColumnDef> columns = new ArrayList<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                columns.add(new ColumnDef(text(in), ColumnType.ofCode(in.readByte()), in.readByte() == 1));
            }
            List<IndexDef> indexes = new ArrayList<>();
            for (int n = Varint.readLength(in, in.remaining()); n > 0; n--) {
                String index = text(in);
                boolean unique = in.readByte() == 1;
                List<String> cols = new ArrayList<>();
                for (int k = Varint.readLength(in, in.remaining()); k > 0; k--) {
                    cols.add(text(in));
                }
                indexes.add(new IndexDef(index, cols, unique));
            }
            List<Integer> indexIds = new ArrayList<>();
            for (int k = 0; k < indexes.size(); k++) {
                indexIds.add(Varint.readLength(in, Integer.MAX_VALUE));
            }
            if (in.hasRemaining()) {
                throw new StoreCorruptedException("bytes after a $table row");
            }
            return new Table(id, new TableDef(name, columns, indexes), indexIds);
        } catch (MalformedException | IllegalArgumentException e) {
            throw new StoreCorruptedException("a $table row: " + e.getMessage());
        }
    }

    private static void text(ByteWriter out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    private static String text(ByteReader in) {
        return new String(in.readBytes(Varint.readLength(in, in.remaining())), StandardCharsets.UTF_8);
    }
}
