package dev.vexelray.knowledge.auth;

import java.util.Arrays;

/**
 * Secret bytes (M6 plan §3): a salted password or a token's secret. {@code toString} is {@code "[secret]"}, so a
 * secret logged or put in an exception by mistake shows nothing; {@link #wipe} overwrites it once it is done with.
 */
public final class Secret {

    private final byte[] bytes;

    /** Holds {@code bytes} itself, not a copy: the caller gives it up. */
    public Secret(byte[] bytes) {
        this.bytes = bytes;
    }

    /** The bytes themselves, not a copy. */
    public byte[] bytes() {
        return bytes;
    }

    /** Overwrites the bytes with zeros. */
    public void wipe() {
        Arrays.fill(bytes, (byte) 0);
    }

    @Override
    public String toString() {
        return "[secret]";
    }
}
