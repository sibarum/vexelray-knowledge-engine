package dev.vexelray.knowledge.api;

/**
 * What makes a table an edge type (slice 3 plan §7.1): two of its references, the edge's source and its target. Each
 * is a {@code NOT NULL} reference with its own delete rule and reverse index; the table's rows are entities like any
 * other, with their own IDs and properties, so an edge may itself be the target of another edge. An edge whose source
 * is also its parent is co-located with its source: its out-edges are one range under the source.
 *
 * @param source the reference column naming the edge's source
 * @param target the reference column naming the edge's target; another column than the source
 */
public record EdgeDef(String source, String target) {

    public EdgeDef {
        Names.check("column", source);
        Names.check("column", target);
        if (source.equals(target)) {
            throw new IllegalArgumentException("an edge's source and target are one column: " + source);
        }
    }
}
