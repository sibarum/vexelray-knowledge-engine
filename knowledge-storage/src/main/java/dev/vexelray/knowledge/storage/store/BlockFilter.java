package dev.vexelray.knowledge.storage.store;

import java.util.zip.CRC32C;

/**
 * A Bloom filter over the keys of one segment block (slice 6 plan §6.11), so that a point read need not read a block
 * its key is not in. {@value #BITS_PER_KEY} bits a key and {@value #PROBES} probes: about one absent key in a hundred
 * passes. It never refuses a key that was added.
 *
 * <p>It is stored, so what {@link #hash} and the probes compute never changes within a segment format.
 */
final class BlockFilter {

    static final int BITS_PER_KEY = 10;
    static final int PROBES = 7;
    /** Below this many bytes a filter passes noticeably more than its share. */
    private static final int LEAST_BYTES = 8;

    private BlockFilter() {
    }

    /** What a filter knows of {@code key} of {@code objectId}: CRC32C of both, spread over 64 bits. */
    static long hash(int objectId, byte[] key) {
        CRC32C crc = new CRC32C();
        crc.update(objectId >>> 24);
        crc.update(objectId >>> 16);
        crc.update(objectId >>> 8);
        crc.update(objectId);
        crc.update(key, 0, key.length);
        long h = crc.getValue() + 0x9E3779B97F4A7C15L;
        h = (h ^ h >>> 30) * 0xBF58476D1CE4E5B9L;
        h = (h ^ h >>> 27) * 0x94D049BB133111EBL;
        return h ^ h >>> 31;
    }

    /** The filter holding the first {@code count} of {@code hashes}. */
    static byte[] of(long[] hashes, int count) {
        byte[] filter = new byte[Math.max(LEAST_BYTES, (int) (((long) count * BITS_PER_KEY + 7) / 8))];
        for (int i = 0; i < count; i++) {
            for (int p = 0; p < PROBES; p++) {
                long bit = bit(hashes[i], p, filter.length);
                filter[(int) (bit >>> 3)] |= (byte) (1 << (bit & 7));
            }
        }
        return filter;
    }

    /** Whether a key with this hash may have been added; {@code false} is certain. */
    static boolean mayHold(byte[] filter, long hash) {
        for (int p = 0; p < PROBES; p++) {
            long bit = bit(hash, p, filter.length);
            if ((filter[(int) (bit >>> 3)] & 1 << (bit & 7)) == 0) {
                return false;
            }
        }
        return true;
    }

    private static long bit(long hash, int probe, int bytes) {
        long from = hash & 0xFFFFFFFFL;
        long step = hash >>> 32 | 1;
        return (from + probe * step) % (bytes * 8L);
    }
}
