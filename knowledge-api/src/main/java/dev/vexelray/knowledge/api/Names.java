package dev.vexelray.knowledge.api;

/** The rule for table, column and index names. */
final class Names {

    /** The longest name, in characters. */
    static final int MAX_LENGTH = 128;

    private Names() {
    }

    /**
     * Checks a name: an ASCII letter or underscore, then ASCII letters, digits and underscores, at most
     * {@link #MAX_LENGTH} characters. System tables' names begin with a dollar sign, which this refuses, so a user
     * table can never take one.
     */
    /** The longest system table name, in characters. */
    static final int MAX_SYSTEM_LENGTH = 400;

    /**
     * Checks a table's own name: a name as {@link #check} has it, or a system table's, a dollar sign then lower-case
     * ASCII letters, digits, underscores, {@code @} and {@code :} (an embedding space's vector table,
     * {@code $vec:doc@v1:chunk}, slice 4 plan §7.2). Only the engine makes system tables: the schema changes and
     * registration refuse one from a user.
     */
    static void checkTable(String name) {
        if (name != null && name.startsWith("$")) {
            if (name.length() < 2 || name.length() > MAX_SYSTEM_LENGTH) {
                throw new IllegalArgumentException("bad system table name: " + name);
            }
            for (int i = 1; i < name.length(); i++) {
                char c = name.charAt(i);
                if (!(c == '_' || c == '@' || c == ':' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9')) {
                    throw new IllegalArgumentException("bad system table name: " + name);
                }
            }
            return;
        }
        check("table", name);
    }

    static void check(String what, String name) {
        if (name == null || name.isEmpty() || name.length() > MAX_LENGTH) {
            throw new IllegalArgumentException("bad " + what + " name: " + name);
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = c == '_' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || i > 0 && c >= '0' && c <= '9';
            if (!ok) {
                throw new IllegalArgumentException("bad " + what + " name: " + name);
            }
        }
    }
}
