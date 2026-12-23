package dev.vexelray.knowledge.raft;

import java.util.List;

/**
 * What a step asks of its host, <b>in this order</b>:
 *
 * <ol>
 *   <li>{@link #ballot} is put on disk. Nothing else is done before it is there.</li>
 *   <li>{@link #messages} are sent. They need not wait for {@link #write}: whatever does wait is not in them yet.</li>
 *   <li>{@link #write} is appended to the log, in the order of the steps that asked. Once it is on disk the host says
 *       {@link Input.Forced}; it may force several at once, and take other steps meanwhile.</li>
 *   <li>Everything up to {@link #committed} is applied, in order. It is on this replica's disk too.</li>
 * </ol>
 *
 * @param ballot    to be forced first; {@code null} if it did not change
 * @param messages  to be sent
 * @param write     to be appended; {@code null} if nothing is
 * @param committed the index up to which records are committed and forced here; unchanged if there is nothing new
 * @param change    why the role, the term or the leader is not what it was; {@code null} if they are
 */
public record Output(Ballot ballot, List<Message> messages, Write write, long committed, Change change) {

    /**
     * Records for the log. If the log has records from {@code from} on, these replace them all.
     *
     * @param number counts up from 1 since the core was made
     * @param from   the first one's index
     */
    public record Write(long number, long from, List<Entry> entries) {
    }

    /**
     * A change worth telling (slice 7 plan N-19).
     *
     * @param leader the leader now known; 0 if none
     * @param why    in a few words
     */
    public record Change(Role role, long term, int leader, String why) {
    }
}
