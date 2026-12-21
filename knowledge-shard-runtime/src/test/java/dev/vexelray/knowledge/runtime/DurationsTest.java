package dev.vexelray.knowledge.runtime;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A setting's duration, spelled as the runtime spells a frame (R-10). */
final class DurationsTest {

    @Test
    void eachUnit() {
        assertEquals(Duration.ofNanos(7), Durations.parse("7ns"));
        assertEquals(Duration.ofNanos(100_000), Durations.parse("100us"));
        assertEquals(Duration.ofMillis(500), Durations.parse("500ms"));
        assertEquals(Duration.ofSeconds(10), Durations.parse(" 10s "));
        assertEquals(Duration.ofMinutes(5), Durations.parse("5m"));
        assertEquals(Duration.ofHours(1), Durations.parse("1h"));
        assertEquals(Duration.ofDays(30), Durations.parse("30d"));
        assertEquals(300_000_000L, Durations.micros("5m"));
        assertEquals(500_000L, Durations.micros("500ms"));
    }

    @Test
    void refusesWhatIsNotADuration() {
        for (String bad : new String[]{"", "10", "s", "-1s", "10 s", "10w", "1.5s", "99999999999999999999s"}) {
            assertThrows(IllegalArgumentException.class, () -> Durations.parse(bad), bad);
        }
    }
}
