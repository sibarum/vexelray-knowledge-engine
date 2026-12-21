package dev.vexelray.knowledge.server;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** M6, A-11: {@code --init-admin} reads the password from stdin into an init file the shard consumes. */
final class InitAdminTest {

    static ByteArrayInputStream stdin(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void theFlagBecomesAnInitFileTheShardDeletesOnceRead() throws Exception {
        for (List<String> flag : List.of(List.of("--init-admin=root"), List.of("--init-admin", "root"))) {
            String[] args = new String[flag.size() + 1];
            args[0] = "--knowledge.dir=d";
            for (int i = 0; i < flag.size(); i++) {
                args[i + 1] = flag.get(i);
            }
            String[] out = InitAdmin.apply(args, null, stdin("s3cret pass\n"));
            assertEquals("--knowledge.dir=d", out[0]);
            assertEquals("--knowledge.auth.init.consume=true", out[2]);
            assertTrue(out[1].startsWith("--knowledge.auth.init.file="), Arrays.toString(out));
            Path file = Path.of(out[1].substring("--knowledge.auth.init.file=".length()));
            assertEquals(List.of("root", "s3cret pass"), Files.readAllLines(file));
            assertTrue(Arrays.stream(out).noneMatch(a -> a.contains("s3cret")), "the password is in no argument");
            Files.delete(file);
        }
    }

    @Test
    void withoutTheFlagNothingChangesAndAnEmptyPasswordIsRefused() {
        String[] args = {"--knowledge.dir=d"};
        assertSame(args, InitAdmin.apply(args, null, stdin("")));
        assertArrayEquals(args, InitAdmin.apply(args, null, stdin("x\n")));
        assertThrows(IllegalArgumentException.class, () -> InitAdmin.apply(new String[]{"--init-admin=root"}, null,
                stdin("")));
        assertThrows(IllegalArgumentException.class, () -> InitAdmin.apply(new String[]{"--init-admin="}, null,
                stdin("pw\n")));
    }
}
