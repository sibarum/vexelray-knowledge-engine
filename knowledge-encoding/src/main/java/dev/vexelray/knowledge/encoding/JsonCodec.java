package dev.vexelray.knowledge.encoding;

import dev.vexelray.knowledge.api.Json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The binary form of a {@code json} value, as a row stores it (slice 2 plan §7.1):
 *
 * <pre>
 * format    1 byte, {@value #FORMAT}
 * value     a tag byte, then:
 *             0 null, 1 false, 2 true: nothing
 *             3 number: the scale as 4 bytes, a varint length, the unscaled two's-complement bytes
 *             4 string: a varint length, UTF-8
 *             5 array: a varint count, the items
 *             6 object: a varint count, then per field in key order a varint length, the key's UTF-8, the value
 * </pre>
 *
 * Reading checks the canonical form: keys strictly in code point order (so none repeats), numbers without trailing
 * zeros, nesting within {@link Json#MAX_DEPTH}.
 */
public final class JsonCodec {

    /** The format this codec writes and reads. */
    public static final int FORMAT = 1;

    private static final int NULL = 0;
    private static final int FALSE = 1;
    private static final int TRUE = 2;
    private static final int NUMBER = 3;
    private static final int STRING = 4;
    private static final int ARRAY = 5;
    private static final int OBJECT = 6;

    private static final int MAX_LENGTH = 1 << 30;

    private JsonCodec() {
    }

    public static byte[] encode(Json value) {
        ByteWriter out = new ByteWriter();
        out.writeByte(FORMAT);
        write(out, value);
        return out.toByteArray();
    }

    public static Json decode(byte[] bytes) {
        ByteReader in = new ByteReader(bytes);
        int format = in.readByte();
        if (format != FORMAT) {
            throw new MalformedException("json format " + format);
        }
        Json v = read(in, 1);
        if (in.hasRemaining()) {
            throw new MalformedException(in.remaining() + " bytes after a json value");
        }
        return v;
    }

    private static void write(ByteWriter out, Json value) {
        switch (value) {
            case Json.Null n -> out.writeByte(NULL);
            case Json.Bool b -> out.writeByte(b.value() ? TRUE : FALSE);
            case Json.Num n -> {
                out.writeByte(NUMBER);
                out.writeInt(n.value().scale());
                byte[] unscaled = n.value().unscaledValue().toByteArray();
                Varint.write(out, unscaled.length);
                out.writeBytes(unscaled);
            }
            case Json.Str s -> {
                out.writeByte(STRING);
                writeText(out, s.value());
            }
            case Json.Arr a -> {
                out.writeByte(ARRAY);
                Varint.write(out, a.items().size());
                for (Json item : a.items()) {
                    write(out, item);
                }
            }
            case Json.Obj o -> {
                out.writeByte(OBJECT);
                Varint.write(out, o.fields().size());
                for (Map.Entry<String, Json> e : o.fields().entrySet()) {
                    writeText(out, e.getKey());
                    write(out, e.getValue());
                }
            }
        }
    }

    private static void writeText(ByteWriter out, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        Varint.write(out, b.length);
        out.writeBytes(b);
    }

    private static String readText(ByteReader in) {
        int n = Varint.readLength(in, Math.min(MAX_LENGTH, in.remaining()));
        return Utf8.decode(in.readBytes(n));
    }

    private static Json read(ByteReader in, int depth) {
        if (depth > Json.MAX_DEPTH) {
            throw new MalformedException("json nested deeper than " + Json.MAX_DEPTH);
        }
        int tag = in.readByte();
        try {
            return switch (tag) {
                case NULL -> Json.NULL;
                case FALSE -> Json.FALSE;
                case TRUE -> Json.TRUE;
                case NUMBER -> {
                    int scale = in.readInt();
                    int n = Varint.readLength(in, in.remaining());
                    if (n == 0) {
                        throw new MalformedException("json number without digits");
                    }
                    BigDecimal d = new BigDecimal(new BigInteger(in.readBytes(n)), scale);
                    Json.Num num = new Json.Num(d);
                    if (num.value().scale() != scale || d.signum() == 0 && scale != 0) {
                        throw new MalformedException("json number not normalized: " + d);
                    }
                    yield num;
                }
                case STRING -> new Json.Str(readText(in));
                case ARRAY -> {
                    int n = Varint.readLength(in, in.remaining());
                    List<Json> items = new ArrayList<>(n);
                    for (int i = 0; i < n; i++) {
                        items.add(read(in, depth + 1));
                    }
                    yield new Json.Arr(items);
                }
                case OBJECT -> {
                    int n = Varint.readLength(in, in.remaining());
                    Map<String, Json> fields = new LinkedHashMap<>();
                    String last = null;
                    for (int i = 0; i < n; i++) {
                        String key = readText(in);
                        if (last != null && Json.KEY_ORDER.compare(last, key) >= 0) {
                            throw new MalformedException("json keys out of order: " + last + ", " + key);
                        }
                        fields.put(key, read(in, depth + 1));
                        last = key;
                    }
                    yield new Json.Obj(fields);
                }
                default -> throw new MalformedException("json tag " + tag);
            };
        } catch (IllegalArgumentException e) {
            throw new MalformedException("bad json: " + e.getMessage());
        }
    }
}
