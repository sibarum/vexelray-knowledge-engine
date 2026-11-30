package dev.vexelray.knowledge.expr;

/** An expression that does not type, or IR that does not read: an unknown column, wrong operand types, bad text. */
public final class ExprException extends RuntimeException {

    public ExprException(String message) {
        super(message);
    }
}
