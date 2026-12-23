package dev.vexelray.knowledge.api;

/**
 * A change may or may not have been applied, and this cannot tell which: its answer was lost, and it could not be asked
 * for again in time. Look before doing it again. {@link Engine#settle} tells how a commit with an idempotency key ended,
 * while the key is remembered.
 */
public final class OutcomeUnknown extends EngineException {

    public OutcomeUnknown(String message) {
        super(message);
    }

    public OutcomeUnknown(String message, Throwable cause) {
        super(message, cause);
    }
}
