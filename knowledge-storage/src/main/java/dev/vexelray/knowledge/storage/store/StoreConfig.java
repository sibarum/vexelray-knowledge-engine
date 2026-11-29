package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.log.LogConfig;

/**
 * The version store's sizes.
 *
 * @param log              the log's
 * @param memtableBytes    the active memtable is frozen for flushing once it holds about this much
 * @param blockBytes       a segment's data blocks are about this size
 * @param compactionWidth  how many segments a size-tiered compaction merges, at least 2
 * @param sizeRatio        segments merge as a tier when the largest is at most this many times the smallest
 * @param maxSegments      past this many segments, the smallest run merges whatever its sizes
 */
public record StoreConfig(LogConfig log, long memtableBytes, int blockBytes, int compactionWidth, double sizeRatio,
                          int maxSegments) {

    /** 64 MiB memtables, 16 KiB blocks, tiers of 4 within 4× of each other, at most 16 segments. */
    public static final StoreConfig DEFAULT = new StoreConfig(LogConfig.DEFAULT, 64L << 20, 16 << 10, 4, 4.0, 16);

    public StoreConfig {
        if (memtableBytes < 1 || blockBytes < 1 || compactionWidth < 2 || sizeRatio < 1 || maxSegments < compactionWidth) {
            throw new IllegalArgumentException("bad store config");
        }
    }
}
