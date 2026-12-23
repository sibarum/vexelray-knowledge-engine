package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.io.AppendFile;
import dev.vexelray.knowledge.storage.io.FileIO;

import java.io.IOException;

/** Replacing a small file whole: written beside it, forced, renamed over it, and the directory synced. */
final class WholeFile {

    private WholeFile() {
    }

    /** Makes {@code bytes} the content of {@code name}, durably. A crash leaves the old content or the new. */
    static void replace(FileIO io, String name, String temp, byte[] bytes) throws IOException {
        io.delete(temp);
        try (AppendFile f = io.create(temp)) {
            f.append(bytes);
            f.force();
        }
        io.rename(temp, name);
        io.syncDirectory();
    }
}
