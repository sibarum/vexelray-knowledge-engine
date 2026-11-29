package dev.vexelray.knowledge.api;

/**
 * A request the engine refuses or cannot complete: an unknown table, a row that does not fit, a trusted snapshot
 * outside its window, a read that timed out waiting, a shard that failed. A commit's refusal is an {@link Outcome},
 * not this.
 */
public class EngineException extends RuntimeException {

    public EngineException(String message) {
        super(message);
    }

    public EngineException(String message, Throwable cause) {
        super(message, cause);
    }
}
