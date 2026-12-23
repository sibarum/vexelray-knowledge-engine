package dev.vexelray.knowledge.api;

/**
 * What was asked was not done, and never will be, because the server no longer holds the session it was asked in (slice
 * 7 plan N-10): the server started again, another replica leads, or the client was away for longer than the server keeps
 * its session ({@code knowledge.session.resume}). The transaction is over and nothing of it is applied; it can be begun
 * again, which {@link Engine#run} does by itself. A shorter break of the link ends nothing.
 */
public final class SessionLost extends EngineException {

    public SessionLost(String message) {
        super(message);
    }
}
