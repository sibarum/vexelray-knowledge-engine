package dev.vexelray.knowledge.api;

import java.time.Instant;
import java.util.UUID;

/**
 * The column types of slice 1 and the Java value each holds. A value is always one of these classes, or
 * {@code null}; a column never holds a value of another type.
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
 * </table>
 *
 * <p>Each type has a permanent {@link #code()}, written into keys and the catalog. Codes 10, 11 and 12 are reserved
 * for {@code decimal}, {@code json} and arrays (slice 1 plan §2); later types take codes above them.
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
    ID(9, 12);

    /** The first code not reserved; types added later number from here. */
    public static final int FIRST_UNRESERVED_CODE = 13;

    private final int code;
    private final int width;

    ColumnType(int code, int width) {
        this.code = code;
        this.width = width;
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
     * @throws IllegalStateException for {@link #TEXT} and {@link #BYTES}
     */
    public int width() {
        if (width < 0) {
            throw new IllegalStateException(this + " is variable-width");
        }
        return width;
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
     * for {@link #TIMESTAMP} whole microseconds within the range of a {@code long}, for {@link #ID} 96 bits.
     * {@code null} passes; whether a column may hold it is the column's business.
     *
     * @return {@code value}
     * @throws IllegalArgumentException if it is not
     */
    public Object check(Object value) {
        if (value == null) {
            return null;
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
        };
        if (!ok) {
            throw new IllegalArgumentException("not a " + this + " value: " + describe(value));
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

    private static boolean wellFormed(String s) {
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
