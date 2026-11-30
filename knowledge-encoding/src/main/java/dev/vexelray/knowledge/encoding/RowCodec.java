package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Json;
import dev.vexelray.knowledge.api.Row;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * The row codec (slice 1 plan §7.1). A row is stored as:
 *
 * <pre>
 * format      1 byte, {@value #FORMAT}
 * count       varint: the number of columns the row was written with
 * nulls       ceil(count / 8) bytes; bit i (least significant first) set when column i is null
 * fixed       each non-null fixed-width column, in column order, big-endian at its type's width
 * offsets     4 bytes per non-null variable-width column: where its bytes end, from the start of the data below
 * data        the variable-width columns' bytes, in column order: text as UTF-8; bytes as they are; decimal as
 *             {@link Decimals} stores it; json as {@link JsonCodec} does; an array as a varint count, a null
 *             bitmap as above, then each non-null element, fixed-width ones at their width and variable-width
 *             ones as a varint length and their bytes
 * </pre>
 *
 * The column count is what makes adding a nullable column free: a row written before the column existed has a
 * smaller count, and reads it as {@code null}. Rows have no checksum of their own; the log record or segment block
 * that holds one has.
 */
public final class RowCodec {

    /** The row format this codec writes and reads. */
    public static final int FORMAT = 1;

    /** The most columns a row may have. */
    public static final int MAX_COLUMNS = 4096;

    private RowCodec() {
    }

    /**
     * Encodes {@code row} as a row of {@code types}.
     *
     * @throws IllegalArgumentException if the row has a different number of values, or a value of the wrong type
     */
    public static byte[] encode(List<ColumnType> types, Row row) {
        int n = types.size();
        if (row.size() != n) {
            throw new IllegalArgumentException(n + " column types for a row of " + row.size());
        }
        if (n > MAX_COLUMNS) {
            throw new IllegalArgumentException("more than " + MAX_COLUMNS + " columns");
        }
        ByteWriter out = new ByteWriter();
        out.writeByte(FORMAT);
        Varint.write(out, n);
        byte[] nulls = new byte[(n + 7) / 8];
        for (int i = 0; i < n; i++) {
            types.get(i).check(row.get(i));
            if (row.isNull(i)) {
                nulls[i / 8] |= (byte) (1 << (i % 8));
            }
        }
        out.writeBytes(nulls);

        int variable = 0;
        for (int i = 0; i < n; i++) {
            ColumnType t = types.get(i);
            if (row.isNull(i)) {
                continue;
            }
            if (t.isFixedWidth()) {
                writeFixed(out, t, row.get(i));
            } else {
                variable++;
            }
        }

        int table = out.size();
        for (int k = 0; k < variable; k++) {
            out.writeInt(0);
        }
        int dataStart = out.size();
        int k = 0;
        for (int i = 0; i < n; i++) {
            ColumnType t = types.get(i);
            if (row.isNull(i) || t.isFixedWidth()) {
                continue;
            }
            Object v = row.get(i);
            out.writeBytes(variableBytes(t, v));
            out.setInt(table + 4 * k++, out.size() - dataStart);
        }
        return out.toByteArray();
    }

    /**
     * Decodes a row as a row of {@code types}. A row written with fewer columns, before columns were added, has
     * {@code null} in each column it lacks.
     *
     * @throws MalformedException if the bytes are not a row of {@code types}
     */
    public static Row decode(List<ColumnType> types, byte[] bytes) {
        ByteReader in = new ByteReader(bytes);
        int format = in.readByte();
        if (format != FORMAT) {
            throw new MalformedException("row format " + format);
        }
        int count = Varint.readLength(in, MAX_COLUMNS);
        if (count > types.size()) {
            throw new MalformedException("a row of " + count + " columns read as " + types.size());
        }
        byte[] nulls = in.readBytes((count + 7) / 8);
        for (int i = count; i < nulls.length * 8; i++) {
            if ((nulls[i / 8] >> (i % 8) & 1) != 0) {
                throw new MalformedException("null bit set past the last column");
            }
        }
        Object[] values = new Object[types.size()];
        int variable = 0;
        for (int i = 0; i < count; i++) {
            if (isNull(nulls, i)) {
                continue;
            }
            ColumnType t = types.get(i);
            if (t.isFixedWidth()) {
                values[i] = readFixed(in, t);
            } else {
                variable++;
            }
        }
        int[] ends = new int[variable];
        for (int k = 0; k < variable; k++) {
            ends[k] = in.readInt();
        }
        int dataLength = in.remaining();
        int k = 0;
        int start = 0;
        for (int i = 0; i < count; i++) {
            ColumnType t = types.get(i);
            if (isNull(nulls, i) || t.isFixedWidth()) {
                continue;
            }
            int end = ends[k++];
            if (end < start || end > dataLength) {
                throw new MalformedException("column " + i + " ends at " + end);
            }
            byte[] b = in.readBytes(end - start);
            values[i] = fromVariableBytes(t, b);
            start = end;
        }
        if (in.hasRemaining()) {
            throw new MalformedException(in.remaining() + " bytes after the row");
        }
        return Row.of(values);
    }

    private static boolean isNull(byte[] nulls, int i) {
        return (nulls[i / 8] >> (i % 8) & 1) != 0;
    }

    private static void writeFixed(ByteWriter out, ColumnType t, Object v) {
        switch (t) {
            case BOOL -> out.writeByte((Boolean) v ? 1 : 0);
            case INT4 -> out.writeInt((Integer) v);
            case INT8 -> out.writeLong((Long) v);
            case FLOAT8 -> out.writeLong(Double.doubleToLongBits((Double) v));
            case UUID -> {
                UUID u = (UUID) v;
                out.writeLong(u.getMostSignificantBits());
                out.writeLong(u.getLeastSignificantBits());
            }
            case TIMESTAMP -> out.writeLong(ColumnType.toMicros((Instant) v));
            case ID -> IdCodec.write(out, (Id) v);
            default -> throw new IllegalStateException(t + " is variable-width");
        }
    }

    private static Object readFixed(ByteReader in, ColumnType t) {
        return switch (t) {
            case BOOL -> {
                int b = in.readByte();
                if (b > 1) {
                    throw new MalformedException("bool byte " + b);
                }
                yield b == 1;
            }
            case INT4 -> in.readInt();
            case INT8 -> in.readLong();
            case FLOAT8 -> Double.longBitsToDouble(in.readLong());
            case UUID -> new UUID(in.readLong(), in.readLong());
            case TIMESTAMP -> ColumnType.fromMicros(in.readLong());
            case ID -> IdCodec.read(in);
            default -> throw new IllegalStateException(t + " is variable-width");
        };
    }

    /** The stored bytes of a non-null value of a variable-width type. */
    static byte[] variableBytes(ColumnType t, Object v) {
        return switch (t) {
            case TEXT -> ((String) v).getBytes(StandardCharsets.UTF_8);
            case BYTES -> (byte[]) v;
            case DECIMAL -> Decimals.toRow((BigDecimal) v);
            case JSON -> JsonCodec.encode((Json) v);
            default -> {
                if (!t.isArray()) {
                    throw new IllegalStateException(t + " is fixed-width");
                }
                yield arrayBytes(t.elementType(), (List<?>) v);
            }
        };
    }

    /** The value of a variable-width type from its stored bytes. */
    static Object fromVariableBytes(ColumnType t, byte[] b) {
        return switch (t) {
            case TEXT -> Utf8.decode(b);
            case BYTES -> b;
            case DECIMAL -> Decimals.fromRow(b);
            case JSON -> JsonCodec.decode(b);
            default -> {
                if (!t.isArray()) {
                    throw new IllegalStateException(t + " is fixed-width");
                }
                yield arrayFrom(t.elementType(), b);
            }
        };
    }

    private static byte[] arrayBytes(ColumnType element, List<?> items) {
        ByteWriter out = new ByteWriter();
        int n = items.size();
        Varint.write(out, n);
        byte[] nulls = new byte[(n + 7) / 8];
        for (int i = 0; i < n; i++) {
            if (items.get(i) == null) {
                nulls[i / 8] |= (byte) (1 << (i % 8));
            }
        }
        out.writeBytes(nulls);
        for (Object e : items) {
            if (e == null) {
                continue;
            }
            if (element.isFixedWidth()) {
                writeFixed(out, element, e);
            } else {
                byte[] b = variableBytes(element, e);
                Varint.write(out, b.length);
                out.writeBytes(b);
            }
        }
        return out.toByteArray();
    }

    private static List<Object> arrayFrom(ColumnType element, byte[] bytes) {
        ByteReader in = new ByteReader(bytes);
        int n = Varint.readLength(in, ColumnType.MAX_ARRAY_LENGTH);
        byte[] nulls = in.readBytes((n + 7) / 8);
        for (int i = n; i < nulls.length * 8; i++) {
            if ((nulls[i / 8] >> (i % 8) & 1) != 0) {
                throw new MalformedException("null bit set past the last element");
            }
        }
        List<Object> items = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            if (isNull(nulls, i)) {
                items.add(null);
            } else if (element.isFixedWidth()) {
                items.add(readFixed(in, element));
            } else {
                int len = Varint.readLength(in, in.remaining());
                items.add(fromVariableBytes(element, in.readBytes(len)));
            }
        }
        if (in.hasRemaining()) {
            throw new MalformedException(in.remaining() + " bytes after an array");
        }
        return Collections.unmodifiableList(items);
    }
}
