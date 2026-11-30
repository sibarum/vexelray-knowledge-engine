package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.ColumnType;

import java.math.BigDecimal;
import java.math.BigInteger;

/**
 * Encodings of {@code decimal} values (slice 2 plan §7.1).
 *
 * <p><b>Key</b> (after the type code). A value is first stripped of trailing zeros, so equal values ({@code 1.0},
 * {@code 1.00}) have one key. A nonzero magnitude is {@code 0.D × 10^E} with {@code D} its digits, the first nonzero:
 *
 * <pre>
 * negative   0x01, then the positive encoding of its magnitude with every byte inverted
 * zero       0x02
 * positive   0x03, E as 8 bytes big-endian with the sign bit flipped, D as base-100 pairs (a last odd digit
 *            padded with 0), each pair as one byte 1..100, then the terminator 0x00
 * </pre>
 *
 * Among positives a larger exponent is larger, then digits compare lexicographically, and since {@code D} never
 * ends in zero, a proper prefix (fewer digits, the terminator below every pair) is smaller. Inverting reverses all of
 * it for negatives, whose inverted terminator {@code 0xFF} is above every inverted pair. Every part is
 * self-delimiting, so the prefix property holds.
 *
 * <p><b>Row</b>: the scale as 4 bytes, then the unscaled value's two's-complement bytes; the row keeps the scale.
 */
public final class Decimals {

    private static final int NEGATIVE = 0x01;
    private static final int ZERO = 0x02;
    private static final int POSITIVE = 0x03;
    private static final int TERMINATOR = 0x00;

    private Decimals() {
    }

    /** {@code d} without trailing zeros; zero as {@link BigDecimal#ZERO}. The value its key decodes to. */
    public static BigDecimal normalize(BigDecimal d) {
        return d.signum() == 0 ? BigDecimal.ZERO : d.stripTrailingZeros();
    }

    static void writeKey(ByteWriter out, BigDecimal value) {
        BigDecimal d = normalize(value);
        if (d.signum() == 0) {
            out.writeByte(ZERO);
            return;
        }
        String digits = d.unscaledValue().abs().toString();
        long exponent = (long) digits.length() - d.scale();
        if (d.signum() > 0) {
            out.writeByte(POSITIVE);
            writeMagnitude(out, exponent, digits, 0);
        } else {
            out.writeByte(NEGATIVE);
            writeMagnitude(out, exponent, digits, 0xFF);
        }
    }

    private static void writeMagnitude(ByteWriter out, long exponent, String digits, int flip) {
        long e = exponent ^ Long.MIN_VALUE;
        for (int shift = 56; shift >= 0; shift -= 8) {
            out.writeByte((int) (e >>> shift & 0xFF) ^ flip);
        }
        for (int i = 0; i < digits.length(); i += 2) {
            int hi = digits.charAt(i) - '0';
            int lo = i + 1 < digits.length() ? digits.charAt(i + 1) - '0' : 0;
            out.writeByte((hi * 10 + lo + 1) ^ flip);
        }
        out.writeByte(TERMINATOR ^ flip);
    }

    static BigDecimal readKey(ByteReader in) {
        int sign = in.readByte();
        return switch (sign) {
            case ZERO -> BigDecimal.ZERO;
            case POSITIVE -> readMagnitude(in, 0);
            case NEGATIVE -> readMagnitude(in, 0xFF).negate();
            default -> throw new MalformedException("decimal sign byte " + sign);
        };
    }

    private static BigDecimal readMagnitude(ByteReader in, int flip) {
        long e = 0;
        for (int k = 0; k < 8; k++) {
            e = e << 8 | (in.readByte() ^ flip);
        }
        long exponent = e ^ Long.MIN_VALUE;
        StringBuilder digits = new StringBuilder();
        while (true) {
            int b = in.readByte() ^ flip;
            if (b == TERMINATOR) {
                break;
            }
            if (b > 100) {
                throw new MalformedException("decimal digit pair " + (b - 1));
            }
            int pair = b - 1;
            digits.append((char) ('0' + pair / 10)).append((char) ('0' + pair % 10));
            if (digits.length() > ColumnType.MAX_DECIMAL_DIGITS + 1) {
                throw new MalformedException("a decimal of more than " + ColumnType.MAX_DECIMAL_DIGITS + " digits");
            }
        }
        if (!digits.isEmpty() && digits.charAt(digits.length() - 1) == '0') {
            digits.setLength(digits.length() - 1);
        }
        if (digits.isEmpty() || digits.charAt(0) == '0' || digits.charAt(digits.length() - 1) == '0') {
            throw new MalformedException("decimal digits not normalized: " + digits);
        }
        long scale = digits.length() - exponent;
        if (scale < Integer.MIN_VALUE || scale > Integer.MAX_VALUE) {
            throw new MalformedException("decimal exponent " + exponent);
        }
        return new BigDecimal(new BigInteger(digits.toString()), (int) scale);
    }

    static byte[] toRow(BigDecimal d) {
        ByteWriter out = new ByteWriter();
        out.writeInt(d.scale());
        out.writeBytes(d.unscaledValue().toByteArray());
        return out.toByteArray();
    }

    static BigDecimal fromRow(byte[] b) {
        if (b.length < 5) {
            throw new MalformedException("a decimal of " + b.length + " bytes");
        }
        ByteReader in = new ByteReader(b);
        int scale = in.readInt();
        BigDecimal d = new BigDecimal(new BigInteger(in.readBytes(in.remaining())), scale);
        if (d.precision() > ColumnType.MAX_DECIMAL_DIGITS) {
            throw new MalformedException("a decimal of " + d.precision() + " digits");
        }
        return d;
    }
}
