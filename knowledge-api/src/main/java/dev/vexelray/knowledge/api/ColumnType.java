package dev.vexelray.knowledge.api;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The column types and the Java value each holds. A value is always one of these classes, or {@code null}; a column
 * never holds a value of another type.
 *
 * <table>
 *   <caption>Types, values and their order</caption>
 *   <tr><th>Type</th><th>Java value</th><th>Value order</th></tr>
 *   <tr><td>{@link #BOOL}</td><td>{@link Boolean}</td><td>false before true</td></tr>
 *   <tr><td>{@link #INT4}</td><td>{@link Integer}</td><td>numeric</td></tr>
 *   <tr><td>{@link #INT8}</td><td>{@link Long}</td><td>numeric</td></tr>
 *   <tr><td>{@link #FLOAT8}</td><td>{@link Double}</td><td>{@link Double#compare}: −∞, negatives, −0.0, 0.0,
 *       positives, +∞, NaN (one NaN)</td></tr>
 *   <tr><td>{@link #TEXT}</td><td>{@link String}, well-formed UTF-16</td><td>by Unicode code point, which is
 *       UTF-8 byte order (not {@link String#compareTo}, which differs above U+FFFF)</td></tr>
 *   <tr><td>{@link #BYTES}</td><td>{@code byte[]}</td><td>unsigned lexicographic</td></tr>
 *   <tr><td>{@link #UUID}</td><td>{@link java.util.UUID}</td><td>its 16 bytes, unsigned (not
 *       {@link java.util.UUID#compareTo}, which is signed)</td></tr>
 *   <tr><td>{@link #TIMESTAMP}</td><td>{@link Instant} with whole microseconds, UTC</td><td>chronological</td></tr>
 *   <tr><td>{@link #ID}</td><td>{@link Id} that fits in 96 bits</td><td>{@link Id#compareTo}</td></tr>
 *   <tr><td>{@link #DECIMAL}</td><td>{@link BigDecimal} of at most {@value #MAX_DECIMAL_DIGITS} digits</td>
 *       <td>numeric ({@link BigDecimal#compareTo}): {@code 1.0} and {@code 1.00} are equal, though a row keeps the
 *       scale it was written with</td></tr>
 *   <tr><td>{@link #JSON}</td><td>{@link Json}</td><td>none: equality only, never a key</td></tr>
 *   <tr><td>the {@code _ARRAY} types</td><td>{@link List} of the element type's values, elements may be
 *       {@code null}</td><td>lexicographic by element, a proper prefix first</td></tr>
 * </table>
 *
 * <p>Each type has a permanent {@link #code()}, written into keys and the catalog. Code 12, reserved in slice 1 for
 * arrays, is unused: an array type's code is {@value #ARRAY_CODE_BASE} plus its element type's code, so each array
 * type, like every other type, is one byte in the catalog. Later scalar types take codes from
 * {@link #FIRST_UNRESERVED_CODE}.
 */
public enum ColumnType {

    BOOL(1, 1),
    INT4(2, 4),
    INT8(3, 8),
    FLOAT8(4, 8),
    TEXT(5, -1),
    BYTES(6, -1),
    UUID(7, 16),
    TIMESTAMP(8, 8),
    ID(9, 12),
    DECIMAL(10, -1),
    JSON(11, -1),
    BOOL_ARRAY(BOOL),
    INT4_ARRAY(INT4),
    INT8_ARRAY(INT8),
    FLOAT8_ARRAY(FLOAT8),
    TEXT_ARRAY(TEXT),
    BYTES_ARRAY(BYTES),
    UUID_ARRAY(UUID),
    TIMESTAMP_ARRAY(TIMESTAMP),
    ID_ARRAY(ID),
    DECIMAL_ARRAY(DECIMAL);

    /** The first scalar code not taken or reserved; scalar types added later number from here. */
    public static final int FIRST_UNRESERVED_CODE = 13;

    /** An array type's code is this plus its element type's. */
    public static final int ARRAY_CODE_BASE = 128;

    /** The most significant digits a {@link #DECIMAL} value may have. */
    public static final int MAX_DECIMAL_DIGITS = 1000;

    /** The most elements an array value may have. */
    public static final int MAX_ARRAY_LENGTH = 1 << 20;

    private final int code;
    private final int width;
    private final ColumnType element;

    ColumnType(int code, int width) {
        this.code = code;
        this.width = width;
        this.element = null;
    }

    ColumnType(ColumnType element) {
        this.code = ARRAY_CODE_BASE + element.code;
        this.width = -1;
        this.element = element;
    }

    /** The type's permanent code, 1 to 255. */
    public int code() {
        return code;
    }

    /** Whether every value of the type is the same number of bytes. */
    public boolean isFixedWidth() {
        return width > 0;
    }

    /**
     * Bytes per value of a fixed-width type, as stored in a row.
     *
     * @throws IllegalStateException for a variable-width type
     */
    public int width() {
        if (width < 0) {
            throw new IllegalStateException(this + " is variable-width");
        }
        return width;
    }

    /** Whether this is an array type. */
    public boolean isArray() {
        return element != null;
    }

    /**
     * The type of an array type's elements.
     *
     * @throws IllegalStateException if this is not an array type
     */
    public ColumnType elementType() {
        if (element == null) {
            throw new IllegalStateException(this + " is not an array type");
        }
        return element;
    }

    /**
     * The array type whose elements are of {@code element}.
     *
     * @throws IllegalArgumentException for {@link #JSON} and array types, which have no array type
     */
    public static ColumnType arrayOf(ColumnType element) {
        for (ColumnType t : values()) {
            if (t.element == element) {
                return t;
            }
        }
        throw new IllegalArgumentException(element + " has no array type");
    }

    /** Whether values of the type have an order, and so may be key parts and indexed. Only {@link #JSON} has not. */
    public boolean isOrdered() {
        return this != JSON;
    }

    /** The type with this code. */
    public static ColumnType ofCode(int code) {
        for (ColumnType t : values()) {
            if (t.code == code) {
                return t;
            }
        }
        throw new IllegalArgumentException("no column type has code " + code);
    }

    /**
     * Checks that {@code value} is a value of this type: the right class, and for {@link #TEXT} well-formed UTF-16,
     * for {@link #TIMESTAMP} whole microseconds within the range of a {@code long}, for {@link #ID} 96 bits, for
     * {@link #DECIMAL} at most {@value #MAX_DECIMAL_DIGITS} digits, for an array at most
     * {@value #MAX_ARRAY_LENGTH} elements each {@code null} or a value of the element type. {@code null} passes;
     * whether a column may hold it is the column's business.
     *
     * @return {@code value}
     * @throws IllegalArgumentException if it is not
     */
    public Object check(Object value) {
        if (value == null) {
            return null;
        }
        if (element != null) {
            if (!(value instanceof List<?> list) || list.size() > MAX_ARRAY_LENGTH) {
                throw new IllegalArgumentException("not a " + this + " value: " + describe(value));
            }
            for (Object e : list) {
                try {
                    element.check(e);
                } catch (IllegalArgumentException x) {
                    throw new IllegalArgumentException("not a " + this + " value: " + x.getMessage(), x);
                }
            }
            return value;
        }
        boolean ok = switch (this) {
            case BOOL -> value instanceof Boolean;
            case INT4 -> value instanceof Integer;
            case INT8 -> value instanceof Long;
            case FLOAT8 -> value instanceof Double;
            case TEXT -> value instanceof String s && wellFormed(s);
            case BYTES -> value instanceof byte[];
            case UUID -> value instanceof java.util.UUID;
            case TIMESTAMP -> value instanceof Instant i && i.getNano() % 1000 == 0 && inMicroRange(i);
            case ID -> value instanceof Id id && id.fitsIn96Bits();
            case DECIMAL -> value instanceof BigDecimal d && d.precision() <= MAX_DECIMAL_DIGITS;
            case JSON -> value instanceof Json;
            default -> throw new IllegalStateException(this + " is an array type");
        };
        if (!ok) {
            throw new IllegalArgumentException("not a " + this + " value: " + describe(value));
        }
        return value;
    }

    /**
     * An immutable copy of a checked value: an array becomes an unmodifiable list, and every {@code byte[]}, alone or
     * as an element, is copied. Other values are immutable already.
     */
    public static Object copy(Object value) {
        if (value instanceof byte[] b) {
            return b.clone();
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object e : list) {
                out.add(e instanceof byte[] b ? b.clone() : e);
            }
            return Collections.unmodifiableList(out);
        }
        return value;
    }

    /** Microseconds since the epoch of a checked {@link #TIMESTAMP} value. */
    public static long toMicros(Instant i) {
        long seconds = i.getEpochSecond();
        long micros = i.getNano() / 1000;
        if (seconds < 0 && micros > 0) {        // so the lowest representable micros do not overflow on the way
            seconds++;
            micros -= 1_000_000L;
        }
        return Math.addExact(Math.multiplyExact(seconds, 1_000_000L), micros);
    }

    /** The {@link #TIMESTAMP} value of microseconds since the epoch. */
    public static Instant fromMicros(long micros) {
        return Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1000);
    }

    private static boolean inMicroRange(Instant i) {
        try {
            toMicros(i);
            return true;
        } catch (ArithmeticException e) {
            return false;
        }
    }

    static boolean wellFormed(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 == s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    private static String describe(Object value) {
        return value.getClass().getSimpleName() + " " + value;
    }
}
