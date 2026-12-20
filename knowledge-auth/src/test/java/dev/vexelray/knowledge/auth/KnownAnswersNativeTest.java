package dev.vexelray.knowledge.auth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * M6's W0 (A-10): the JDK's SHA-256, HMAC, PBKDF2 and SecureRandom work in a native binary built with empty
 * reachability config. Runs {@code knowledge-auth-check}, which {@code -Pnative} builds, and expects every known
 * answer to pass.
 */
final class KnownAnswersNativeTest {

    @Test
    void theNativeBinaryPassesEveryKnownAnswer() throws IOException, InterruptedException {
        String property = System.getProperty("native.binary");
        Path binary = Path.of(property + (System.getProperty("os.name").startsWith("Windows") ? ".exe" : ""));
        assertTrue(Files.isExecutable(binary), "no native binary at " + binary);
        Process p = new ProcessBuilder(binary.toString()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(60, TimeUnit.SECONDS), "the native check did not finish");
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, p.exitValue(), out);
        assertTrue(out.contains("known answers: all pass"), out);
    }
}
