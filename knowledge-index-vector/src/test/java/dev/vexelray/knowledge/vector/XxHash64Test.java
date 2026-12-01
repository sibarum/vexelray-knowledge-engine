package dev.vexelray.knowledge.vector;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** The digest's hash is XXH64: its published values, short (one tail path each) and long (the 32-byte stripes). */
final class XxHash64Test {

    static long h(String s) {
        return XxHash64.hash(s.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void publishedValues() {
        assertEquals(0xEF46DB3751D8E999L, h(""));
        assertEquals(0xD24EC4F1A98C6E5BL, h("a"));
        assertEquals(0x44BC2CF5AD770999L, h("abc"));
        assertEquals(0xFBCEA83C8A378BF1L, h("Nobody inspects the spammish repetition"));
    }

    @Test
    void everyLengthAndSeedDiffers() {
        java.util.Set<Long> seen = new java.util.HashSet<>();
        byte[] bytes = new byte[100];
        for (int n = 0; n <= 100; n++) {
            byte[] in = java.util.Arrays.copyOf(bytes, n);
            assertEquals(true, seen.add(XxHash64.hash(in)), "length " + n);
        }
        assertNotEquals(XxHash64.hash(new byte[3], 0), XxHash64.hash(new byte[3], 1));
    }
}
