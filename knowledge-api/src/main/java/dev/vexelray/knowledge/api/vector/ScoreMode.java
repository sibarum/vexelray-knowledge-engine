package dev.vexelray.knowledge.api.vector;

/**
 * How a query scores a vector against its query vector (architecture.md §5.2). Every mode is derived from the same
 * stored data: the raw vector and its coefficient c = 1/‖v‖.
 *
 * <table>
 *   <caption>Scoring modes</caption>
 *   <tr><th>Mode</th><th>Score</th><th>Best</th></tr>
 *   <tr><td>{@link #DOT}</td><td>a·b</td><td>highest</td></tr>
 *   <tr><td>{@link #COSINE}</td><td>(a·b)·c<sub>a</sub>·c<sub>b</sub></td><td>highest</td></tr>
 *   <tr><td>{@link #L2}</td><td>‖a − b‖</td><td>lowest</td></tr>
 *   <tr><td>{@link #L2_UNIT}</td><td>‖c<sub>a</sub>a − c<sub>b</sub>b‖</td><td>lowest; ranks as {@link #COSINE}
 *       does</td></tr>
 * </table>
 *
 * A zero vector has coefficient 0 and no direction, so it has no {@link #COSINE} or {@link #L2_UNIT} score.
 */
public enum ScoreMode {
    DOT(true, true),
    COSINE(true, false),
    L2(false, true),
    L2_UNIT(false, false);

    private final boolean similarity;
    private final boolean lengthCounts;

    ScoreMode(boolean similarity, boolean lengthCounts) {
        this.similarity = similarity;
        this.lengthCounts = lengthCounts;
    }

    /** Whether a higher score is better (a similarity), rather than a lower one (a distance). */
    public boolean similarity() {
        return similarity;
    }

    /** Whether a vector's length counts, so a zero vector has a score. */
    public boolean lengthCounts() {
        return lengthCounts;
    }

    /** Its name in the IR's text form: {@code dot}, {@code cosine}, {@code l2}, {@code l2_unit}. */
    public String text() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }
}
