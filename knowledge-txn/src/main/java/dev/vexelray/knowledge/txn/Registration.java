package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.CheckDef;
import dev.vexelray.knowledge.api.ColumnDef;
import dev.vexelray.knowledge.api.EdgeDef;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.IndexDef;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.TableDef;
import dev.vexelray.knowledge.expr.Compiler;
import dev.vexelray.knowledge.expr.ExprException;
import dev.vexelray.knowledge.expr.IrText;
import dev.vexelray.knowledge.expr.Scope;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * Schema compatibility (slice 2 plan §4, §7.3): what registering a generated table definition over a stored one
 * changes, or why it may not. Components are matched by name. Compatible: a new nullable column (a new reference
 * column among them), a new index, a new check. Anything else is refused, each difference described: an edge's source
 * or target among them (slice 3 plan §7.1).
 */
final class Registration {

    private Registration() {
    }

    /**
     * The stored table with the generated one's compatible additions: its columns where they were and new ones at the
     * end, its indexes, references and checks and the new ones after them.
     *
     * @param problems where each incompatible difference is added
     * @return the merged definition, equal to {@code stored} if nothing changes
     */
    static TableDef merge(TableDef stored, TableDef generated, List<String> problems) {
        String t = stored.name();
        List<ColumnDef> columns = new ArrayList<>(stored.columns());
        for (ColumnDef c : stored.columns()) {
            Optional<ColumnDef> g = column(generated, c.name());
            if (g.isEmpty()) {
                problems.add(t + "." + c.name() + ": removed");
            } else if (g.get().type() != c.type()) {
                problems.add(t + "." + c.name() + ": " + name(c) + " → " + name(g.get()));
            } else if (g.get().notNull() != c.notNull()) {
                problems.add(t + "." + c.name() + ": " + nullability(c) + " → " + nullability(g.get()));
            }
        }
        List<String> added = new ArrayList<>();
        for (ColumnDef g : generated.columns()) {
            if (!stored.hasColumn(g.name())) {
                if (g.notNull()) {
                    problems.add(t + "." + g.name() + ": added, but not nullable");
                }
                columns.add(g);
                added.add(g.name());
            }
        }
        List<RefDef> references = new ArrayList<>(stored.references());
        for (RefDef r : stored.references()) {
            Optional<RefDef> g = generated.references().stream().filter(x -> x.column().equals(r.column())).findFirst();
            if (g.isEmpty()) {
                if (generated.hasColumn(r.column())) {
                    problems.add(t + "." + r.column() + ": no longer a reference to " + r.target());
                }
            } else if (!g.get().equals(r)) {
                problems.add(t + "." + r.column() + ": " + describe(r) + " → " + describe(g.get()));
            }
        }
        for (RefDef g : generated.references()) {
            if (stored.references().stream().noneMatch(r -> r.column().equals(g.column()))) {
                if (added.contains(g.column())) {
                    references.add(g);
                } else if (stored.hasColumn(g.column())) {
                    problems.add(t + "." + g.column() + ": became " + describe(g));
                }
            }
        }
        List<IndexDef> indexes = new ArrayList<>(stored.indexes());
        for (IndexDef i : stored.indexes()) {
            Optional<IndexDef> g = generated.indexes().stream().filter(x -> x.name().equals(i.name())).findFirst();
            if (g.isEmpty()) {
                problems.add("index " + i.name() + ": removed");
            } else if (!g.get().equals(i)) {
                problems.add("index " + i.name() + ": " + describe(i) + " → " + describe(g.get()));
            }
        }
        for (IndexDef g : generated.indexes()) {
            if (stored.indexes().stream().noneMatch(i -> i.name().equals(g.name()))) {
                indexes.add(g);
            }
        }
        if (!java.util.Objects.equals(stored.parent(), generated.parent())) {
            problems.add(t + ": parent " + stored.parent() + " → " + generated.parent());
        }
        if (!java.util.Objects.equals(stored.extensionOf(), generated.extensionOf())) {
            problems.add(t + ": extension of " + stored.extensionOf() + " → " + generated.extensionOf());
        }
        if (!java.util.Objects.equals(stored.edge(), generated.edge())) {
            problems.add(t + ": edge " + describe(stored.edge()) + " → " + describe(generated.edge()));
        }
        List<CheckDef> checks = new ArrayList<>(stored.checks());
        for (CheckDef k : stored.checks()) {
            Optional<CheckDef> g = generated.checks().stream().filter(x -> x.name().equals(k.name())).findFirst();
            if (g.isEmpty()) {
                problems.add("check " + t + "." + k.name() + ": removed");
            } else if (!canonical(g.get()).equals(canonical(k))) {
                problems.add("check " + t + "." + k.name() + ": " + canonical(k) + " → " + canonical(g.get()));
            }
        }
        for (CheckDef g : generated.checks()) {
            if (stored.checks().stream().noneMatch(k -> k.name().equals(g.name()))) {
                checks.add(g);
            }
        }
        try {
            return new TableDef(t, columns, indexes, references, checks, stored.parent(), stored.extensionOf(),
                    stored.edge());
        } catch (IllegalArgumentException e) {
            problems.add(e.getMessage());
            return stored;
        }
    }

    /**
     * What is wrong with a table's references and checks: a reference to a table that does not exist, a check that
     * does not parse, type or yield {@code bool}.
     *
     * Also: a reference to an extension table, a parent chain that loops, an extension of a table that does not
     * exist or is itself an extension.
     *
     * @param lookup the table of that name as it will be, or null if there is none
     */
    static List<String> validate(TableDef def, Function<String, TableDef> lookup) {
        List<String> problems = new ArrayList<>();
        Function<String, TableDef> find = n -> n.equals(def.name()) ? def : lookup.apply(n);
        for (RefDef r : def.references()) {
            TableDef target = find.apply(r.target());
            if (target == null) {
                problems.add(def.name() + "." + r.column() + " references " + r.target() + ", which does not exist");
            } else if (target.extensionOf() != null) {
                problems.add(def.name() + "." + r.column() + " references " + r.target() + ", an extension");
            }
        }
        if (def.hierarchical()) {
            java.util.Set<String> seen = new java.util.HashSet<>();
            for (TableDef t = def; t != null && t.hierarchical(); t = find.apply(t.parentRef().target())) {
                if (!seen.add(t.name())) {
                    problems.add("the parents of " + def.name() + " loop through " + t.name());
                    break;
                }
            }
        }
        if (def.extensionOf() != null) {
            TableDef base = find.apply(def.extensionOf());
            if (base == null || base.extensionOf() != null) {
                problems.add(def.name() + " extends " + def.extensionOf() + ", which is not an entity table");
            }
        }
        for (CheckDef k : def.checks()) {
            try {
                Compiler.predicate(Catalog.checkExpr(k), scope(def));
            } catch (ExprException | IllegalArgumentException e) {
                problems.add("check " + def.name() + "." + k.name() + ": " + e.getMessage());
            }
        }
        return problems;
    }

    /**
     * What is wrong with a graph over the tables as they will be (slice 3 plan §7.3): a node table that does not exist
     * or is an extension; a label whose table does not exist, an edge label whose table is not an edge table, a
     * reference label whose column is not a reference or whose table is not a node; an edge or reference whose end is
     * not a node.
     *
     * @param lookup the table of that name as it will be, or null if there is none
     */
    static List<String> validate(GraphDef graph, Function<String, TableDef> lookup) {
        List<String> problems = new ArrayList<>();
        String g = "graph " + graph.name();
        for (String n : graph.nodes()) {
            TableDef t = lookup.apply(n);
            if (t == null) {
                problems.add(g + ": node " + n + " does not exist");
            } else if (t.extensionOf() != null) {
                problems.add(g + ": node " + n + " is an extension");
            }
        }
        for (GraphDef.Label l : graph.labels()) {
            String label = g + ": label " + l.name();
            TableDef t = lookup.apply(l.table());
            if (t == null) {
                problems.add(label + ": table " + l.table() + " does not exist");
                continue;
            }
            List<String> ends = new ArrayList<>();
            if (l.isReference()) {
                Optional<RefDef> r = t.references().stream().filter(x -> x.column().equals(l.column())).findFirst();
                if (r.isEmpty()) {
                    problems.add(label + ": " + l.defaultName() + " is not a reference");
                    continue;
                }
                ends.add(l.table());
                ends.add(r.get().target());
            } else if (!t.isEdge()) {
                problems.add(label + ": " + l.table() + " is not an edge table");
                continue;
            } else {
                for (String column : List.of(t.edge().source(), t.edge().target())) {
                    t.references().stream().filter(x -> x.column().equals(column)).findFirst()
                            .ifPresent(x -> ends.add(x.target()));
                }
            }
            for (String end : ends) {
                if (!graph.nodes().contains(end)) {
                    problems.add(label + ": " + end + " is not a node of the graph");
                }
            }
        }
        return problems;
    }

    /**
     * What is wrong with an embedding space over the tables as they will be (slice 4 plan §7.2): a table that does not
     * exist, or is an extension or a system table; a source that is not a column of every table.
     *
     * @param lookup the table of that name as it will be, or null if there is none
     */
    static List<String> validate(EmbeddingDef space, Function<String, TableDef> lookup) {
        List<String> problems = new ArrayList<>();
        String e = "embedding " + space.key();
        for (String n : space.tables()) {
            TableDef t = lookup.apply(n);
            if (t == null) {
                problems.add(e + ": table " + n + " does not exist");
            } else if (t.extensionOf() != null) {
                problems.add(e + ": table " + n + " is an extension, not an entity table");
            } else {
                for (String s : space.sources()) {
                    if (!t.hasColumn(s)) {
                        problems.add(e + ": source " + s + " is not a column of " + n);
                    }
                }
            }
        }
        return problems;
    }

    /**
     * What a registration may not change in a stored space (slice 4 plan §7.2): its tables, sources, element type,
     * dimensions or synchronicity. A new model is a new version, with a new key. Its HNSW indexes and threshold may
     * change; its state is the catalog's, not the declaration's.
     */
    static List<String> compare(EmbeddingDef stored, EmbeddingDef declared) {
        List<String> problems = new ArrayList<>();
        String e = "embedding " + stored.key();
        if (!stored.tables().equals(declared.tables())) {
            problems.add(e + ": tables " + stored.tables() + " → " + declared.tables());
        }
        if (!stored.sources().equals(declared.sources())) {
            problems.add(e + ": sources " + stored.sources() + " → " + declared.sources());
        }
        if (stored.type() != declared.type() || stored.dims() != declared.dims()) {
            problems.add(e + ": " + stored.type() + "[" + stored.dims() + "] → " + declared.type() + "["
                    + declared.dims() + "]");
        }
        if (stored.synchronous() != declared.synchronous()) {
            problems.add(e + ": synchronous " + stored.synchronous() + " → " + declared.synchronous());
        }
        if (!problems.isEmpty()) {
            problems.add(e + ": a new model or new sources is a new version, with a new key");
        }
        return problems;
    }

    /** The columns of one row of {@code def}, named without a source, as a check sees them. */
    static Scope scope(TableDef def) {
        return (source, column) -> {
            if (source.isEmpty() && def.hasColumn(column)) {
                return def.columns().get(def.columnIndex(column)).type();
            }
            throw new ExprException("table " + def.name() + " has no column " + (source.isEmpty() ? "" : source + ".")
                    + column);
        };
    }

    private static String canonical(CheckDef k) {
        try {
            return IrText.print(Catalog.checkExpr(k));
        } catch (IllegalArgumentException e) {
            return k.expr();
        }
    }

    private static Optional<ColumnDef> column(TableDef def, String name) {
        return def.columns().stream().filter(c -> c.name().equals(name)).findFirst();
    }

    private static String name(ColumnDef c) {
        return c.type().name().toLowerCase(Locale.ROOT);
    }

    private static String nullability(ColumnDef c) {
        return c.notNull() ? "not null" : "nullable";
    }

    private static String describe(RefDef r) {
        return "a reference to " + r.target() + " on delete " + r.onDelete();
    }

    private static String describe(EdgeDef e) {
        return e == null ? "none" : "from " + e.source() + " to " + e.target();
    }

    private static String describe(IndexDef i) {
        return (i.unique() ? "unique on " : "on ") + i.columns();
    }
}
