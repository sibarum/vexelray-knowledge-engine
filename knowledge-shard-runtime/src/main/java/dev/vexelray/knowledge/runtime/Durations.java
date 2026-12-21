package dev.vexelray.knowledge.runtime;

import java.time.Duration;

/**
 * A setting's duration, spelled as the runtime spells a daemon's frame: a whole number and a unit, {@code ns},
 * {@code us}, {@code ms}, {@code s}, {@code m}, {@code h} or {@code d} ({@code "10s"}, {@code "500ms"}).
 */
public final class Durations {

    private Durations() {
    }

    /** {@code text} as a duration; refuses a number with no unit, a unit it does not know, and a negative. */
    public static Duration parse(String text) {
        String t = text.strip();
        int i = 0;
        while (i < t.length() && Character.isDigit(t.charAt(i))) {
            i++;
        }
        if (i == 0 || i == t.length()) {
            throw new IllegalArgumentException("a duration is a whole number and a unit (10s, 500ms): '" + text + "'");
        }
        long n;
        try {
            n = Long.parseLong(t.substring(0, i));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("a duration too long: '" + text + "'", e);
        }
        return switch (t.substring(i)) {
            case "ns" -> Duration.ofNanos(n);
            case "us" -> Duration.ofNanos(Math.multiplyExact(n, 1_000L));
            case "ms" -> Duration.ofMillis(n);
            case "s" -> Duration.ofSeconds(n);
            case "m" -> Duration.ofMinutes(n);
            case "h" -> Duration.ofHours(n);
            case "d" -> Duration.ofDays(n);
            default -> throw new IllegalArgumentException("no duration unit '" + t.substring(i) + "' in '" + text
                    + "': ns, us, ms, s, m, h or d");
        };
    }

    /** {@code text} in microseconds, the engine's unit of time. */
    public static long micros(String text) {
        Duration d = parse(text);
        return Math.addExact(Math.multiplyExact(d.getSeconds(), 1_000_000L), d.getNano() / 1_000);
    }
}
