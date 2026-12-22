package dev.vexelray.knowledge.api;

/**
 * A write, or a priority transaction's claims, refused at the call rather than at commit (architecture.md §7.3),
 * because the commit could not succeed. The transaction is as it was before the call.
 *
 * <p>The {@link #outcome} says why: {@link Outcome.Claimed} if a priority transaction has claimed a row, and, in a
 * priority transaction only, {@link Outcome.Conflict} if a row changed after its snapshot, before it was claimed.
 */
public final class WriteRefused extends EngineException {

    private final transient Outcome outcome;

    public WriteRefused(Outcome outcome) {
        super(describe(outcome));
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
