package dev.vexelray.knowledge.api;

/**
 * An entity ID (architecture.md §3.4): the identity of every entity, and so of every row, node and edge entity.
 * Assigned by the engine on insert, never changed, never reused.
 *
 * <p>In memory an ID is always the 128-bit form, as two {@code long}s read big-endian:
 *
 * <pre>
 * bits   0–47   timestamp: milliseconds since the Unix epoch       ┐
 * bits  48–63   classifier: the entity's base type, by catalog id  │ the 96-bit ID
 * bits  64–79   generator, low 16 bits                             │
 * bits  80–95   sequence, low 16 bits                              ┘
 * bits  96–111  generator, high 16 bits                            ┐ added by the 128-bit form;
 * bits 112–127  sequence, high 16 bits                             ┘ zero in every 96-bit ID
 * </pre>
 *
 * A 96-bit ID is the 128-bit ID with its last 32 bits zero, so widening keeps every ID verbatim. IDs order as their
 * big-endian bytes, unsigned, at either width; {@link #compareTo} is that order. Slice 1 stores and sends only 96-bit
 * IDs: the encoding writes 12 bytes and refuses an ID that does not {@link #fitsIn96Bits() fit}.
 *
 * @param high bits 0–63: timestamp and classifier
 * @param low  bits 64–127: generator and sequence, low halves first
 */
public record Id(long high, long low) implements Comparable<Id> {

    /** The largest timestamp an ID holds: 2<sup>48</sup> − 1 milliseconds, about the year 10,889. */
    public static final long MAX_TIMESTAMP = (1L << 48) - 1;

    /** The largest classifier: 65,535 entity types. */
    public static final int MAX_CLASSIFIER = 0xFFFF;

    /** The largest generator or sequence a 96-bit ID holds. */
    public static final int MAX_96_BIT_FIELD = 0xFFFF;

    /**
     * The ID with these fields. {@code generator} and {@code sequence} are unsigned 32-bit values; their high halves
     * go into the 128-bit form's added bits, so only values up to {@link #MAX_96_BIT_FIELD} give a 96-bit ID.
     *
     * @throws IllegalArgumentException if {@code timestampMillis} or {@code classifier} is out of range
     */
    public static Id of(long timestampMillis, int classifier, int generator, int sequence) {
        if (timestampMillis < 0 || timestampMillis > MAX_TIMESTAMP) {
            throw new IllegalArgumentException("timestamp out of range: " + timestampMillis);
        }
        if (classifier < 0 || classifier > MAX_CLASSIFIER) {
            throw new IllegalArgumentException("classifier out of range: " + classifier);
        }
        long high = timestampMillis << 16 | classifier;
        long low = (generator & 0xFFFFL) << 48
                | (sequence & 0xFFFFL) << 32
                | (generator >>> 16 & 0xFFFFL) << 16
                | (sequence >>> 16 & 0xFFFFL);
        return new Id(high, low);
    }

    /** Milliseconds since the Unix epoch at allocation. */
    public long timestampMillis() {
        return high >>> 16;
    }

    /** The entity's base type, as the catalog numbers it. */
    public int classifier() {
        return (int) (high & 0xFFFF);
    }

    /** The allocating generator, unsigned 32 bits. */
    public int generator() {
        return (int) ((low >>> 16 & 0xFFFF) << 16 | (low >>> 48 & 0xFFFF));
    }

    /** The generator's counter, unsigned 32 bits. */
    public int sequence() {
        return (int) ((low & 0xFFFF) << 16 | (low >>> 32 & 0xFFFF));
    }

    /** Whether the 128-bit form's added bits are zero, so the ID has a 96-bit encoding. */
    public boolean fitsIn96Bits() {
        return (low & 0xFFFF_FFFFL) == 0;
    }

    /** Big-endian, unsigned: the order of the IDs' bytes, at either width. */
    @Override
    public int compareTo(Id other) {
        int c = Long.compareUnsigned(high, other.high);
        return c != 0 ? c : Long.compareUnsigned(low, other.low);
    }

    /**
     * The ID that {@link #toString} wrote: 24 hex digits for a 96-bit ID, 32 for a 128-bit one.
     *
     * @throws IllegalArgumentException if {@code hex} is not such a string
     */
    public static Id parse(String hex) {
        if (hex.length() != 24 && hex.length() != 32) {
            throw new IllegalArgumentException("not an ID: " + hex);
        }
        for (int i = 0; i < hex.length(); i++) {
            if (Character.digit(hex.charAt(i), 16) < 0) {
                throw new IllegalArgumentException("not an ID: " + hex);
            }
        }
        String full = hex.length() == 24 ? hex + "00000000" : hex;
        return new Id(Long.parseUnsignedLong(full.substring(0, 16), 16), Long.parseUnsignedLong(full.substring(16), 16));
    }

    /** The ID as hex digits: 24 for a 96-bit ID, 32 otherwise. */
    @Override
    public String toString() {
        String hex = String.format("%016x%016x", high, low);
        return fitsIn96Bits() ? hex.substring(0, 24) : hex;
    }
}
