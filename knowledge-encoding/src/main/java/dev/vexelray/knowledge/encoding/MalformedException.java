package dev.vexelray.knowledge.encoding;

/** Bytes that are not a valid encoding: truncated, out of range, or of an unknown format or tag. */
public final class MalformedException extends RuntimeException {

    public MalformedException(String message) {
        super(message);
    }
}
