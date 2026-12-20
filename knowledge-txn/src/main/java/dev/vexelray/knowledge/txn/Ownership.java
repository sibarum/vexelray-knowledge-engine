package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Ddl;
import dev.vexelray.knowledge.api.EmbeddingDef;
import dev.vexelray.knowledge.api.EngineException;
import dev.vexelray.knowledge.api.GraphDef;
import dev.vexelray.knowledge.api.RefDef;
import dev.vexelray.knowledge.api.TableDef;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

/**
 * Who may change the schema (M6 plan A-4, A-20, A-22), checked before a schema change is planned, so that a refusal
 * says nothing about an object the role may not see.
 *
 * <ul>
 *   <li>Any role may create a table. It owns what it creates, and so may change it and grant on it (A-22,
 *       provisional). A new table's references must name tables the role sees.</li>
 *   <li>Changing or dropping a table, or adding an index or a check to it, needs its ownership.</li>
 *   <li>A graph or a space has no owner of its own: creating, changing or dropping one needs ownership of every table
 *       it names (A-4).</li>
 *   <li>A table, graph or space the role may not see is absent: "no table", "no graph", "no embedding" (A-20).</li>
 * </ul>
 *
 * {@code null} access is {@code $owner}'s, which may do everything.
 */
final class Ownership {

    private Ownership() {
    }

    /** Refuses {@code ddl} as a role that may not make it. */
    static void check(Ddl ddl, Access a, Catalog.Schema schema) {
        if (a == null) {
            return;
        }
        switch (ddl) {
            case Ddl.CreateTable(TableDef def) -> references(def, a, Set.of());
            case Ddl.DropTable(String name) -> owns(name, a);
            case Ddl.AddColumn(String name, String column, var type) -> owns(name, a);
            case Ddl.AddIndex(String name, var index) -> owns(name, a);
            case Ddl.AddCheck(String name, var check) -> owns(name, a);
            case Ddl.CreateGraph(GraphDef graph) -> ownsAll(tables(graph), a, Set.of());
            case Ddl.DropGraph(String name) -> {
                GraphDef g = schema.graph(name).filter(a::sees)
                        .orElseThrow(() -> new EngineException("no graph " + name));
                ownsAll(tables(g), a, Set.of());
            }
            case Ddl.CreateEmbedding(EmbeddingDef space) -> ownsAll(space.tables(), a, Set.of());
            case Ddl.DropEmbedding(String key) -> ownsAll(space(key, a, schema).tables(), a, Set.of());
            case Ddl.SetEmbeddingState(String key, var to) -> ownsAll(space(key, a, schema).tables(), a, Set.of());
        }
    }

    /**
     * Refuses registering {@code defs} as a role that may not see an existing table among them, or whose new tables
     * reference tables it may not see: checked before they are compared with what is stored, so the comparison says
     * nothing of a table it may not see.
     */
    static void registering(List<TableDef> defs, Access a, Catalog.Schema schema) {
        if (a == null) {
            return;
        }
        Set<String> named = new TreeSet<>();
        for (TableDef d : defs) {
            named.add(d.name());
        }
        for (TableDef d : defs) {
            if (schema.table(d.name()).isPresent() && !a.sees(d.name())) {
                throw new EngineException("cannot register: table " + d.name() + " exists");
            }
            references(d, a, named);
        }
    }

    /**
     * Refuses a registration's changes as a role that does not own what they change: each stored table among
     * {@code changed}, and every table a changed graph or space names, except the tables it creates.
     */
    static void registered(Collection<TableDef> changed, Collection<GraphDef> graphs, Collection<EmbeddingDef> spaces,
                           Access a, Catalog.Schema schema) {
        if (a == null) {
            return;
        }
        Set<String> creating = new TreeSet<>();
        for (TableDef d : changed) {
            if (schema.table(d.name()).isEmpty()) {
                creating.add(d.name());
            } else if (!d.isSystem()) {
                owns(d.name(), a);
            }
        }
        for (GraphDef g : graphs) {
            ownsAll(tables(g), a, creating);
        }
        for (EmbeddingDef e : spaces) {
            ownsAll(e.tables(), a, creating);
        }
    }

    private static void references(TableDef def, Access a, Set<String> alsoNew) {
        for (RefDef r : def.references()) {
            String t = r.target();
            if (!t.equals(def.name()) && !alsoNew.contains(t) && !a.sees(t)) {
                throw new EngineException("table " + def.name() + "." + r.column() + " references " + t
                        + ": no table " + t);
            }
        }
    }

    private static EmbeddingDef space(String key, Access a, Catalog.Schema schema) {
        return schema.embedding(key).filter(a::sees).orElseThrow(() -> new EngineException("no embedding " + key));
    }

    private static Set<String> tables(GraphDef g) {
        Set<String> out = new TreeSet<>(g.nodes());
        g.labels().forEach(l -> out.add(l.table()));
        return out;
    }

    private static void ownsAll(Collection<String> tables, Access a, Set<String> creating) {
        for (String t : tables) {
            if (!creating.contains(t)) {
                owns(t, a);
            }
        }
    }

    /** Refuses unless {@code a} owns {@code table}: "no table" if it may not see it. */
    private static void owns(String table, Access a) {
        if (!a.sees(table)) {
            throw new EngineException("no table " + table);
        }
        a.requireOwner(table);
    }
}
