package dev.vexelray.knowledge.server;

import java.io.BufferedReader;
import java.io.Console;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * {@code --init-admin=<name>} (M6, A-11): the first admin, made from a password read from the console, or from stdin
 * when there is none, so it is in no command line, environment or log. The name and password go to a file only this
 * user may read, which the server is given as {@code knowledge.auth.init.file}; the shard makes the role from it once
 * it runs, deletes the file ({@code knowledge.auth.init.consume}), and serves.
 */
final class InitAdmin {

    static final String FLAG = "--init-admin";

    private InitAdmin() {
    }

    /** {@code args} with {@code --init-admin=<name>} (or {@code --init-admin <name>}) made an init file, if given. */
    static String[] apply(String[] args, Console console, InputStream stdin) {
        List<String> out = new ArrayList<>();
        String name = null;
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            if (a.equals(FLAG) && i + 1 < args.length) {
                name = args[++i];
            } else if (a.startsWith(FLAG + "=")) {
                name = a.substring(FLAG.length() + 1);
            } else {
                out.add(a);
            }
        }
        if (name == null) {
            return args;
        }
        if (name.isBlank() || name.contains("\n") || name.contains("\r")) {
            throw new IllegalArgumentException(FLAG + " needs a role's name");
        }
        char[] password = password(console, stdin);
        try {
            if (password.length == 0) {
                throw new IllegalArgumentException(FLAG + " read an empty password");
            }
            out.add("--knowledge.auth.init.file=" + write(name, password));
            out.add("--knowledge.auth.init.consume=true");
        } finally {
            Arrays.fill(password, '\0');
        }
        return out.toArray(String[]::new);
    }

    private static char[] password(Console console, InputStream stdin) {
        if (console != null) {
            char[] p = console.readPassword("password for the first admin: ");
            return p == null ? new char[0] : p;
        }
        try {
            String line = new BufferedReader(new InputStreamReader(stdin, StandardCharsets.UTF_8)).readLine();
            return line == null ? new char[0] : line.toCharArray();
        } catch (IOException e) {
            throw new UncheckedIOException("could not read the first admin's password from stdin", e);
        }
    }

    private static Path write(String name, char[] password) {
        try {
            Path file = Files.createTempFile("knowledge-init-admin", ".txt");
            file.toFile().deleteOnExit();
            var f = file.toFile();
            f.setReadable(false, false);
            f.setReadable(true, true);
            f.setWritable(false, false);
            f.setWritable(true, true);
            try (Writer w = Files.newBufferedWriter(file, StandardCharsets.UTF_8)) {
                w.write(name);
                w.write('\n');
                w.write(password);
                w.write('\n');
            }
            return file;
        } catch (IOException e) {
            throw new UncheckedIOException("could not write the first admin's init file", e);
        }
    }
}
