package dev.vexelray.knowledge.api;

/** Isolation levels of slice 1 (architecture.md §6.5). {@code SERIALIZABLE} and {@code READ UNCOMMITTED} come later. */
public enum Isolation {
    /** One snapshot for the whole transaction; write-write conflicts detected. Permits write skew. The default. */
    SNAPSHOT,
    /** A fresh snapshot per statement; write-write conflicts still detected. */
    READ_COMMITTED
}
