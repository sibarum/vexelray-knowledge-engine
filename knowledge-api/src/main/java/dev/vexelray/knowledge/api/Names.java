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
