package dev.vexelray.knowledge.api;

/**
 * A write, or a priority transaction's claims, refused at the call rather than at commit (architecture.md §7.3),
 * because the commit could not succeed. The transaction is as it was before the call.
 *
 * <p>The {@link #outcome} says why: {@link Outcome.Claimed} if a priority transaction has claimed a row, and, in a
 * priority transaction only, {@link Outcome.Conflict} if a row changed after its snapshot, before it was claimed.
 * {@link Engine#run} throws it too, with the outcome of a commit it does not try again, such as
 * {@link Outcome.ConstraintViolated}.
 *
 * <p>Over a link, an insert or a put is not waited for, so its refusal is thrown by the transaction's next other call.
 */
public final class WriteRefused extends EngineException {

    private final transient Outcome outcome;

    public WriteRefused(Outcome outcome) {
        super(describe(outcome));
        this.outcome = outcome;
    }

    /** The refusal of {@code what}, as a client names a write whose answer it did not wait for. */
    public WriteRefused(String what, Outcome outcome) {
        super(what + ": " + describe(outcome));
        this.outcome = outcome;
    }

    public Outcome outcome() {
        return outcome;
    }

    private static String describe(Outcome o) {
        return switch (o) {
            case Outcome.Claimed(var rows, var since) -> "claimed by a priority transaction since " + since + ": "
                    + some(rows);
            case Outcome.Conflict(var rows, var winner) -> "changed after this transaction's snapshot, at " + winner
                    + ": " + some(rows);
            default -> "refused: " + o;
        };
    }

    private static String some(java.util.List<String> rows) {
        return rows.size() <= 5 ? String.join(", ", rows)
                : String.join(", ", rows.subList(0, 5)) + " and " + (rows.size() - 5) + " more";
    }
}
