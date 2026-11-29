package dev.vexelray.knowledge.storage.store;

import java.io.IOException;

/** A segment or the manifest is damaged: a bad checksum, a wrong format, a missing file the manifest names. */
public final class StoreCorruptedException extends IOException {

    public StoreCorruptedException(String message) {
        super(message);
    }
}
