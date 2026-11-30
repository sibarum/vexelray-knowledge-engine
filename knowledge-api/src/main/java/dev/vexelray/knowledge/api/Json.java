package dev.vexelray.knowledge.api;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A {@code json} value (architecture.md §3): an immutable tree in a canonical form, so that equal JSON values are
 * {@link Object#equals equal}. An object's keys are kept in code point order and may not repeat; a number is an exact
 * {@link BigDecimal} with trailing zeros stripped, so {@code 1}, {@code 1.0} and {@code 1e0} are one value. JSON
 * {@code null} ({@link #NULL}) is a value, unlike a {@code null} column.
 *
 * <p>{@link #parse} reads JSON text (RFC 8259) and {@code toString} writes it, canonically: no whitespace, keys
 * sorted.
 */
public sealed interface Json permits Json.Null, Json.Bool, Json.Num, Json.Str, Json.Arr, Json.Obj {

    /** How deeply arrays and objects may nest. */
    int MAX_DEPTH = 256;

    /** JSON {@code null}. */
    Null NULL = new Null();

    /** JSON {@code true}. */
    Bool TRUE = new Bool(true);

    /** JSON {@code false}. */
    Bool FALSE = new Bool(false);

    /** Code point order on strings: UTF-8 byte order, the order of {@code text}. */
    Comparator<String> KEY_ORDER = (a, b) -> {
        int i = 0;
        int j = 0;
        while (i < a.length() && j < b.length()) {
            int x = a.codePointAt(i);
            int y = b.codePointAt(j);
            if (x != y) {
                return Integer.compare(x, y);
            }
            i += Character.charCount(x);
            j += Character.charCount(y);
        }
        return Integer.compare(a.length() - i, b.length() - j);
    };

    record Null() implements Json {
        @Override
        public String toString() {
            return "null";
        }
    }

    record Bool(boolean value) implements Json {
        @Override
        public String toString() {
            return Boolean.toString(value);
        }
    }

    /** A number, held exactly, trailing zeros stripped. */
    record Num(BigDecimal value) implements Json {
        public Num {
            if (value == null || value.precision() > ColumnType.MAX_DECIMAL_DIGITS) {
                throw new IllegalArgumentException("not a JSON number: " + value);
            }
            value = value.signum() == 0 ? BigDecimal.ZERO : value.stripTrailingZeros();
        }

        @Override
        public String toString() {
            return value.toString();
        }
    }

    record Str(String value) implements Json {
        public Str {
            if (value == null || !ColumnType.wellFormed(value)) {
                throw new IllegalArgumentException("not a JSON string: " + value);
            }
        }

        @Override
        public String toString() {
            StringBuilder out = new StringBuilder();
            quote(out, value);
            return out.toString();
        }
    }

    record Arr(List<Json> items) implements Json {
        public Arr {
            items = List.copyOf(items);
            if (maxDepth(items) > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nested deeper than " + MAX_DEPTH);
            }
        }

        @Override
        public String toString() {
            StringBuilder out = new StringBuilder("[");
            for (int i = 0; i < items.size(); i++) {
                out.append(i == 0 ? "" : ",").append(items.get(i));
            }
            return out.append(']').toString();
        }
    }

    /** An object: its fields in key order. */
    record Obj(Map<String, Json> fields) implements Json {
        public Obj {
            TreeMap<String, Json> sorted = new TreeMap<>(KEY_ORDER);
            for (Map.Entry<String, Json> e : fields.entrySet()) {
                new Str(e.getKey());
                if (e.getValue() == null) {
                    throw new IllegalArgumentException("JSON field " + e.getKey() + " has no value");
                }
                sorted.put(e.getKey(), e.getValue());
            }
            if (maxDepth(sorted.values()) > MAX_DEPTH) {
                throw new IllegalArgumentException("JSON nested deeper than " + MAX_DEPTH);
            }
            fields = Collections.unmodifiableSortedMap(sorted);
        }

        @Override
        public String toString() {
            StringBuilder out = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<String, Json> e : fields.entrySet()) {
                out.append(first ? "" : ",");
                quote(out, e.getKey());
                out.append(':').append(e.getValue());
                first = false;
            }
            return out.append('}').toString();
        }
    }

    static Json of(BigDecimal n) {
        return new Num(n);
    }

    static Json of(long n) {
        return new Num(BigDecimal.valueOf(n));
    }

    static Json of(String s) {
        return new Str(s);
    }

    static Json of(boolean b) {
        return b ? TRUE : FALSE;
    }

    /** How deeply this value nests: 1 for a scalar or an empty array or object. */
    default int depth() {
        return switch (this) {
            case Arr a -> 1 + maxDepth(a.items());
            case Obj o -> 1 + maxDepth(o.fields().values());
            default -> 1;
        };
    }

    private static int maxDepth(java.util.Collection<Json> children) {
        int d = 0;
        for (Json j : children) {
            d = Math.max(d, j.depth());
        }
        return d;
    }

    /**
     * Reads JSON text.
     *
     * @throws IllegalArgumentException if it is not one JSON value, has a repeated key, or nests deeper than
     *                                  {@value #MAX_DEPTH}
     */
    static Json parse(String text) {
        Parser p = new Parser(text);
        p.space();
        Json v = p.value(1);
        p.space();
        if (p.i != text.length()) {
            throw p.error("text after the value");
        }
        return v;
    }

    private static void quote(StringBuilder out, String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /** A recursive-descent reader of RFC 8259 text. */
    final class Parser {
        private final String s;
        private int i;

        private Parser(String s) {
            this.s = s;
        }

        private IllegalArgumentException error(String what) {
            return new IllegalArgumentException("bad JSON at " + i + ": " + what);
        }

        private void space() {
            while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t' || s.charAt(i) == '\n'
                    || s.charAt(i) == '\r')) {
                i++;
            }
        }

        private Json value(int depth) {
            if (depth > MAX_DEPTH) {
                throw error("nested deeper than " + MAX_DEPTH);
            }
            if (i >= s.length()) {
                throw error("end of text");
            }
            char c = s.charAt(i);
            return switch (c) {
                case '{' -> object(depth);
                case '[' -> array(depth);
                case '"' -> new Str(string());
                case 't' -> word("true", TRUE);
                case 'f' -> word("false", FALSE);
                case 'n' -> word("null", NULL);
                default -> number();
            };
        }

        private Json word(String w, Json v) {
            if (!s.startsWith(w, i)) {
                throw error("expected " + w);
            }
            i += w.length();
            return v;
        }

        private Json object(int depth) {
            i++;
            Map<String, Json> fields = new TreeMap<>(KEY_ORDER);
            space();
            if (i < s.length() && s.charAt(i) == '}') {
                i++;
                return new Obj(fields);
            }
            while (true) {
                space();
                if (i >= s.length() || s.charAt(i) != '"') {
                    throw error("expected a key");
                }
                String key = string();
                space();
                expect(':');
                space();
                Json v = value(depth + 1);
                if (fields.put(key, v) != null) {
                    throw error("repeated key " + key);
                }
                space();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                    continue;
                }
                expect('}');
                return new Obj(fields);
            }
        }

        private Json array(int depth) {
            i++;
            List<Json> items = new ArrayList<>();
            space();
            if (i < s.length() && s.charAt(i) == ']') {
                i++;
                return new Arr(items);
            }
            while (true) {
                space();
                items.add(value(depth + 1));
                space();
                if (i < s.length() && s.charAt(i) == ',') {
                    i++;
                    continue;
                }
                expect(']');
                return new Arr(items);
            }
        }

        private void expect(char c) {
            if (i >= s.length() || s.charAt(i) != c) {
                throw error("expected " + c);
            }
            i++;
        }

        private String string() {
            i++;
            StringBuilder out = new StringBuilder();
            while (true) {
                if (i >= s.length()) {
                    throw error("unterminated string");
                }
                char c = s.charAt(i++);
                if (c == '"') {
                    break;
                }
                if (c < 0x20) {
                    throw error("control character in a string");
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                if (i >= s.length()) {
                    throw error("unterminated escape");
                }
                char e = s.charAt(i++);
                switch (e) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (i + 4 > s.length()) {
                            throw error("short \\u escape");
                        }
                        try {
                            out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                        } catch (NumberFormatException x) {
                            throw error("bad \\u escape");
                        }
                        i += 4;
                    }
                    default -> throw error("bad escape \\" + e);
                }
            }
            String v = out.toString();
            if (!ColumnType.wellFormed(v)) {
                throw error("unpaired surrogate in a string");
            }
            return v;
        }

        private Json number() {
            int start = i;
            if (i < s.length() && s.charAt(i) == '-') {
                i++;
            }
            if (i < s.length() && s.charAt(i) == '0') {
                i++;
            } else if (!digits()) {
                throw error("expected a value");
            }
            if (i < s.length() && s.charAt(i) == '.') {
                i++;
                if (!digits()) {
                    throw error("expected digits after .");
                }
            }
            if (i < s.length() && (s.charAt(i) == 'e' || s.charAt(i) == 'E')) {
                i++;
                if (i < s.length() && (s.charAt(i) == '+' || s.charAt(i) == '-')) {
                    i++;
                }
                if (!digits()) {
                    throw error("expected digits in the exponent");
                }
            }
            try {
                return new Num(new BigDecimal(s.substring(start, i)));
            } catch (NumberFormatException | ArithmeticException x) {
                throw error("number out of range");
            }
        }

        private boolean digits() {
            int start = i;
            while (i < s.length() && s.charAt(i) >= '0' && s.charAt(i) <= '9') {
                i++;
            }
            return i > start;
        }
    }
}
