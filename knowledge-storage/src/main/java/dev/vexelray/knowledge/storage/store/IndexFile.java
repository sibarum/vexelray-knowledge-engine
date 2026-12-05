package dev.vexelray.knowledge.storage.store;

import dev.vexelray.knowledge.storage.log.LogPosition;

/**
 * A live index file, as the manifest names it (slice 4 plan §7.5): a derived structure checkpointed to a file of its
 * own, such as an HNSW graph. The store does not read it; it keeps the file while the manifest names it, deletes it
 * once replaced, and keeps the log from {@code hold} on, so the index's owner can catch it up after a restart.
 *
 * @param key    the owner's name for the index, unique in the store
 * @param number the file's number: {@link VersionStore#indexFileName}
 * @param hold   where in the log the commits the file does not hold may start
 */
public record IndexFile(String key, long number, LogPosition hold) {
}
