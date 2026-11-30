package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.ColumnType;
import dev.vexelray.knowledge.api.Id;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/**
 * Order-preserving key encoding (slice 1 plan §7.1). A key is a sequence of parts; the unsigned lexicographic order
 * of encoded keys is the order of their values, part by part, each part in its {@link ColumnType}'s value order
 * with {@code null} first.
 *
 * <p>Each part is self-delimiting and self-describing:
 *
 * <ul>
 *   <li>{@code null}: the single byte {@code 0x00}, below every type code;</li>
 *   <li>otherwise the type's {@link ColumnType#code() code}, then:
 *     <ul>
 *       <li>{@code bool}: {@code 0x00} or {@code 0x01};</li>
 *       <li>{@code int4}, {@code int8}, {@code timestamp} (microseconds): big-endian with the sign bit flipped;</li>
 *       <li>{@code float8}: the IEEE bits big-endian, all bits inverted if negative, else the sign bit flipped; NaN
 *           has one encoding, above +∞;</li>
 *       <li>{@code text} (as UTF-8), {@code bytes}: each {@code 0x00} written as {@code 0x00 0xFF}, then the
 *           terminator {@code 0x00 0x01};</li>
 *       <li>{@code uuid}: its 16 bytes; {@code id}: its 12 bytes ({@link IdCodec});</li>
 *       <li>{@code decimal}: as {@link Decimals} describes;</li>
 *       <li>an array: each element as {@code 0x01} then the element as a part, then the terminator {@code 0x00},
 *           so arrays order element by element with a proper prefix first.</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <p>{@code json} has no order and is never a key part.
 *
 * <p><b>The prefix property.</b> Because every part is self-delimiting, the encoding of a key's first <i>n</i> parts
 * is a byte prefix of the whole key's encoding, and the keys whose encodings begin with a key's encoding are exactly
 * the keys that extend it. So the range from a prefix to {@link #prefixEnd} holds exactly the keys extending that
 * prefix: a subtree of a hierarchy (architecture.md §3.3) is one range scan. This is fixed now because changing it
 * means changing the on-disk format.
 */
public final class Keys {

    /** The encoding of a {@code null} part. */
    public static final int NULL = 0x00;

    private static final int ESCAPE = 0x00;
    private static final int ESCAPED_ZERO = 0xFF;
    private static final int TERMINATOR = 0x01;
    private static final int ELEMENT = 0x01;
    private static final int ARRAY_END = 0x00;

    private Keys() {
    }

    /** Encodes a key of {@code values}, each of the type at the same position in {@code types}. */
    public static byte[] encode(List<ColumnType> types, List<?> values) {
        if (types.size() != values.size()) {
            throw new IllegalArgumentException(types.size() + " types for " + values.size() + " values");
        }
        ByteWriter out = new ByteWriter();
        for (int i = 0; i < types.size(); i++) {
            writePart(out, types.get(i), values.get(i));
        }
        return out.toByteArray();
    }

    /**
     * Appends one part.
     *
     * @throws IllegalArgumentException if {@code value} is not a value of {@code type} ({@link ColumnType#check}), or
     *                                  {@code type} has no order ({@code json})
     */
    public static void writePart(ByteWriter out, ColumnType type, Object value) {
        if (!type.isOrdered()) {
            throw new IllegalArgumentException(type + " has no order and cannot be part of a key");
        }
        type.check(value);
        if (value == null) {
            out.writeByte(NULL);
            return;
        }
        out.writeByte(type.code());
        switch (type) {
            case BOOL -> out.writeByte((Boolean) value ? 1 : 0);
            case INT4 -> out.writeInt((Integer) value ^ Integer.MIN_VALUE);
            case INT8 -> out.writeLong((Long) value ^ Long.MIN_VALUE);
            case FLOAT8 -> {
                long bits = Double.doubleToLongBits((Double) value);   // one NaN
                out.writeLong(bits < 0 ? ~bits : bits ^ Long.MIN_VALUE);
            }
            case TEXT -> writeEscaped(out, ((String) value).getBytes(StandardCharsets.UTF_8));
            case BYTES -> writeEscaped(out, (byte[]) value);
            case UUID -> {
                UUID u = (UUID) value;
                out.writeLong(u.getMostSignificantBits());
                out.writeLong(u.getLeastSignificantBits());
            }
            case TIMESTAMP -> out.writeLong(ColumnType.toMicros((Instant) value) ^ Long.MIN_VALUE);
            case ID -> IdCodec.write(out, (Id) value);
            case DECIMAL -> Decimals.writeKey(out, (BigDecimal) value);
            case JSON -> throw new IllegalStateException("unreachable");
            default -> {
                for (Object e : (List<?>) value) {
                    out.writeByte(ELEMENT);
                    writePart(out, type.elementType(), e);
                }
                out.writeByte(ARRAY_END);
            }
        }
    }

    /** Decodes every part of a key, in order. */
    public static List<Object> decode(byte[] key) {
        ByteReader in = new ByteReader(key);
        List<Object> parts = new ArrayList<>();
        while (in.hasRemaining()) {
            parts.add(readPart(in));
        }
        return parts;
    }

    /**
     * Reads one part.
     *
     * @throws MalformedException if the bytes are not a part
     */
    public static Object readPart(ByteReader in) {
        int code = in.readByte();
        if (code == NULL) {
            return null;
        }
        ColumnType type;
        try {
            type = ColumnType.ofCode(code);
        } catch (IllegalArgumentException e) {
            throw new MalformedException("unknown type code " + code + " in a key");
        }
        return switch (type) {
            case BOOL -> {
                int b = in.readByte();
                if (b > 1) {
                    throw new MalformedException("bool byte " + b);
                }
                yield b == 1;
            }
            case INT4 -> in.readInt() ^ Integer.MIN_VALUE;
            case INT8 -> in.readLong() ^ Long.MIN_VALUE;
            case FLOAT8 -> {
                long bits = in.readLong();
                yield Double.longBitsToDouble(bits < 0 ? bits ^ Long.MIN_VALUE : ~bits);
            }
            case TEXT -> Utf8.decode(readEscaped(in));
            case BYTES -> readEscaped(in);
            case UUID -> new UUID(in.readLong(), in.readLong());
            case TIMESTAMP -> ColumnType.fromMicros(in.readLong() ^ Long.MIN_VALUE);
            case ID -> IdCodec.read(in);
            case DECIMAL -> Decimals.readKey(in);
            case JSON -> throw new MalformedException("json in a key");
            default -> readArray(in, type);
        };
    }

    private static List<Object> readArray(ByteReader in, ColumnType type) {
        List<Object> items = new ArrayList<>();
        while (true) {
            int b = in.readByte();
            if (b == ARRAY_END) {
                return java.util.Collections.unmodifiableList(items);
            }
            if (b != ELEMENT) {
                throw new MalformedException("byte " + b + " in an array");
            }
            if (items.size() == ColumnType.MAX_ARRAY_LENGTH) {
                throw new MalformedException("an array of more than " + ColumnType.MAX_ARRAY_LENGTH + " elements");
            }
            int code = in.peekByte();
            if (code != NULL && code != type.elementType().code()) {
                throw new MalformedException("type code " + code + " in a " + type);
            }
            items.add(readPart(in));
        }
    }

    /**
     * The bytes every {@code text} part starting with {@code prefix} begins with: the type code and the escaped
     * prefix, without the terminator. With {@link #prefixEnd}, the range of texts with that prefix. Escaping is byte by
     * byte, so the escaped prefix of a text is the prefix of its escaped form.
     */
    public static byte[] textPrefix(String prefix) {
        ColumnType.TEXT.check(prefix);
        ByteWriter out = new ByteWriter();
        out.writeByte(ColumnType.TEXT.code());
        for (byte b : prefix.getBytes(StandardCharsets.UTF_8)) {
            if (b == ESCAPE) {
                out.writeByte(ESCAPE).writeByte(ESCAPED_ZERO);
            } else {
                out.writeByte(b);
            }
        }
        return out.toByteArray();
    }

    /** Unsigned lexicographic order: the order of the keys' values. */
    public static int compare(byte[] a, byte[] b) {
        return Arrays.compareUnsigned(a, b);
    }

    /** Whether {@code key} begins with {@code prefix}. */
    public static boolean startsWith(byte[] key, byte[] prefix) {
        return key.length >= prefix.length && Arrays.equals(key, 0, prefix.length, prefix, 0, prefix.length);
    }

    /**
     * The smallest byte string greater than every string beginning with {@code prefix}: the exclusive end of the range
     * {@code [prefix, prefixEnd(prefix))} that holds exactly the keys extending it. {@code null} when there is none,
     * because the prefix is empty or all {@code 0xFF}, and the range is unbounded above.
     */
    public static byte[] prefixEnd(byte[] prefix) {
        for (int i = prefix.length - 1; i >= 0; i--) {
            if ((prefix[i] & 0xFF) != 0xFF) {
                byte[] end = Arrays.copyOf(prefix, i + 1);
                end[i]++;
                return end;
            }
        }
        return null;
    }

    private static void writeEscaped(ByteWriter out, byte[] bytes) {
        for (byte b : bytes) {
            if (b == ESCAPE) {
                out.writeByte(ESCAPE).writeByte(ESCAPED_ZERO);
            } else {
                out.writeByte(b);
            }
        }
        out.writeByte(ESCAPE).writeByte(TERMINATOR);
    }

    private static byte[] readEscaped(ByteReader in) {
        ByteWriter out = new ByteWriter();
        while (true) {
            int b = in.readByte();
            if (b != ESCAPE) {
                out.writeByte(b);
                continue;
            }
            int next = in.readByte();
            if (next == TERMINATOR) {
                return out.toByteArray();
            }
            if (next != ESCAPED_ZERO) {
                throw new MalformedException("byte " + next + " after an escape");
            }
            out.writeByte(0);
        }
    }
}
