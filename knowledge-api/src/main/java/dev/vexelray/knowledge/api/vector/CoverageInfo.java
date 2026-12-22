package dev.vexelray.knowledge.api.vector;

import dev.vexelray.knowledge.api.Timestamp;

/**
 * How far an asynchronous embedding version is filled (architecture.md §5.5), as
 * {@link dev.vexelray.knowledge.api.Engine#coverage} answers it.
 *
 * <p>In any snapshot at or above {@code position}, an entity without its current vector had its sources written, or its
 * vector removed, after {@code covered}. While the engine runs, {@code covered} never falls; after a restart it starts
 * again from {@link Timestamp#ZERO}, until the version's tables have been read through.
 *
 * @param space    the version's key
 * @param covered  the timestamp it is covered to
 * @param position how far the engine has followed the commits: a timestamp it has applied
 * @param pending  how many entities are known to lack their current vector; more may be found while it is scanning
 * @param scanning whether it is reading the version's tables to find them
 */
public record CoverageInfo(String space, Timestamp covered, Timestamp position, int pending, boolean scanning) {
}
