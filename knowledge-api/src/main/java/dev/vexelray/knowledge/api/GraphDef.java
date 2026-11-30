package dev.vexelray.knowledge.api;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * A graph (slice 3 plan §7.2, §7.3): a name over node tables and edge labels. It holds no data: every edge is a row
 * of an edge table or a value of a reference column, and the graph only names them, so declaring, changing or dropping
 * one never touches rows. The engine checks it against the tables when it is created or registered: each node table
 * exists and is not an extension, and each label's ends are among the nodes.
 *
 * @param name   the graph's name, unique among graphs
 * @param nodes  its node tables, at least one, distinct
 * @param labels its edge labels, names distinct
 */
public record GraphDef(String name, List<String> nodes, List<Label> labels) {

    /**
     * An edge label: an edge table, whose rows are edges from their source to their target, or a reference column,
     * whose values are edges from the row holding them to the row they name.
     *
     * @param name   the label's name in the graph: by default the edge table's name, or {@code <table>.<column>} for a
     *               reference; a graph may give either a shorter alias, a plain name
     * @param table  the edge table, or the table holding the reference
     * @param column the reference column, or {@code null} for an edge table
     */
    public record Label(String name, String table, String column) {

        public Label {
            int dot = name == null ? -1 : name.indexOf('.');
            if (dot < 0) {
                Names.check("label", name);
            } else {
                Names.check("label", name.substring(0, dot));
                Names.check("label", name.substring(dot + 1));
            }
            Names.check("table", table);
            if (column != null) {
                Names.check("column", column);
            }
        }

        /** An edge table's label under its default name, the table's. */
        public static Label edge(String table) {
            return new Label(table, table, null);
        }

        /** A reference's label under its default name, {@code <table>.<column>}. */
        public static Label reference(String table, String column) {
            return new Label(table + "." + column, table, column);
        }

        /** The same label under {@code alias}. */
        public Label as(String alias) {
            return new Label(alias, table, column);
        }

        /** Whether the label is a reference column, not an edge table. */
        public boolean isReference() {
            return column != null;
        }

        /** The name it has when the graph gives it no alias. */
        public String defaultName() {
            return column == null ? table : table + "." + column;
        }
    }

    public GraphDef {
        Names.check("graph", name);
        nodes = List.copyOf(nodes);
        labels = List.copyOf(labels);
        if (nodes.isEmpty()) {
            throw new IllegalArgumentException("graph " + name + " has no nodes");
        }
        Set<String> seen = new HashSet<>();
        for (String n : nodes) {
            Names.check("table", n);
            if (!seen.add(n)) {
                throw new IllegalArgumentException("graph " + name + " names node " + n + " twice");
            }
        }
        Set<String> names = new HashSet<>();
        Set<String> edges = new HashSet<>();
        for (Label l : labels) {
            if (!names.add(l.name())) {
                throw new IllegalArgumentException("graph " + name + " has two labels named " + l.name());
            }
            if (!edges.add(l.defaultName())) {
                throw new IllegalArgumentException("graph " + name + " names " + l.defaultName() + " twice");
            }
        }
    }

    /** The label named {@code label}, if the graph has one. */
    public Optional<Label> label(String label) {
        return labels.stream().filter(l -> l.name().equals(label)).findFirst();
    }

    /** Whether the graph names the table {@code table}, as a node or as a label's table. */
    public boolean names(String table) {
        return nodes.contains(table) || labels.stream().anyMatch(l -> l.table().equals(table));
    }
}
