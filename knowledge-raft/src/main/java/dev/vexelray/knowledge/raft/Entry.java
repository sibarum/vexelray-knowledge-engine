package dev.vexelray.knowledge.raft;

/**
 * A log record as the core passes it on. What it holds is the host's business.
 *
 * @param index   its place in the log, from 1
 * @param term    the term of the leader that wrote it
 * @param type    the host's record type
 * @param payload its bytes; not copied, so nobody may change them
 */
public record Entry(long index, long term, int type, byte[] payload) {

    @Override
    public String toString() {
        return index + "@" + term;
    }
}
