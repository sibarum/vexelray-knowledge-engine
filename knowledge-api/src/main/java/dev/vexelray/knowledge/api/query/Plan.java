package dev.vexelray.knowledge.api.query;

import java.util.List;

/**
 * A physical query plan as data (slice 2 plan §7.9, {@code EXPLAIN}): each operator, what it does, and the planner's
 * estimated cost of the choice it made, over its inputs. {@link #toString} is the indented text form golden tests
 * compare.
 *
 * @param operator what the node does: {@code scan}, {@code filter}, {@code top-k} and so on
 * @param detail   its arguments, in the IR's text form where they are expressions
 * @param cost     the estimated cost of this node's choice; 0 where there was none to make
 * @param inputs   the nodes it reads from
 */
public record Plan(String operator, String detail, long cost, List<Plan> inputs) {

    public Plan {
        inputs = List.copyOf(inputs);
    }

    @Override
    public String toString() {
        StringBuilder out = new StringBuilder();
        render(out, 0);
        return out.toString();
    }

    private void render(StringBuilder out, int depth) {
        out.append("  ".repeat(depth)).append(operator);
        if (!detail.isEmpty()) {
            out.append(' ').append(detail);
        }
        if (cost > 0) {
            out.append("  [cost ").append(cost).append(']');
        }
        out.append('\n');
        for (Plan p : inputs) {
            p.render(out, depth + 1);
        }
    }
}
