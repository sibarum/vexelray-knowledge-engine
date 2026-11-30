package dev.vexelray.knowledge.expr;

/** An expression that typed but failed on its values: integer overflow, division by zero, a cast that does not fit. */
public final class EvalException extends RuntimeException {

    public EvalException(String message) {
        super(message);
    }
}
