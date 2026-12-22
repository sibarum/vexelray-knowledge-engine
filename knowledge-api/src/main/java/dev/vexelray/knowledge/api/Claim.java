package dev.vexelray.knowledge.api;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * What a priority transaction claims as it begins (architecture.md §7.3): from then until it ends, no other transaction
 * writes it. Given to {@link TxnOptions#withPriority(Claim...)}. A write outside its claims claims its row when it is
 * made, so these need not be complete; what they cover cannot have changed since the transaction's snapshot.
 *
 * <p>While a table is claimed, or anything in it, its definition cannot be changed either.
 */
public sealed interface Claim {

    /** The table it names: a claim needs a grant to write it. */
    String table();

    /**
     * Rows of {@code table}, by ID, whether or not they exist. For an extension's table, by their base's IDs.
     */
    record Rows(String table, List<Id> ids) implements Claim {
        public Rows {
            named(table);
            ids = List.copyOf(new LinkedHashSet<>(ids));
        }
    }

    /** Every row of {@code table}, and every one that could be inserted. */
    record Table(String table) implements Claim {
        public Table {
            named(table);
        }
    }

    /**
     * The row {@code root} of {@code table} and everything below it in its hierarchy, with their extensions: what
     * moving or deleting it rewrites. It needs a grant to write each table of the hierarchy from {@code table} down.
     */
    record Subtree(String table, Id root) implements Claim {
        public Subtree {
            named(table);
            if (root == null) {
                throw new IllegalArgumentException("a subtree of no row");
            }
        }
    }

    static Claim rows(String table, List<Id> ids) {
        return new Rows(table, ids);
    }

    static Claim rows(String table, Id... ids) {
        return new Rows(table, List.of(ids));
    }

    static Claim table(String table) {
        return new Table(table);
    }

    static Claim subtree(String table, Id root) {
        return new Subtree(table, root);
    }

    private static void named(String table) {
        if (table == null || table.isEmpty()) {
            throw new IllegalArgumentException("a claim names a table");
        }
    }

    /** Claims in a few words, for the security audit: tables and counts, no IDs but a subtree's root. */
    static String describe(List<Claim> claims) {
        List<String> out = new ArrayList<>();
        for (Claim c : claims) {
            out.add(switch (c) {
                case Rows r -> r.ids().size() + (r.ids().size() == 1 ? " row of " : " rows of ") + r.table();
                case Table t -> "table " + t.table();
                case Subtree s -> "the subtree of " + s.table() + " " + s.root();
            });
        }
        return out.isEmpty() ? "nothing yet" : String.join(", ", out);
    }
}
