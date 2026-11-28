package dev.vexelray.knowledge.storage.log;

import java.io.IOException;

/**
 * The log holds damage that a crash cannot explain: a bad record in a sealed segment, a missing segment, a header
 * damaged after records were written behind it. Recovery refuses to go on, rather than silently drop acknowledged
 * commits.
 */
public final class LogCorruptedException extends IOException {

    public LogCorruptedException(String message) {
        super(message);
    }
}
