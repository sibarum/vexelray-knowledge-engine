package dev.vexelray.knowledge.runtime;

import java.util.Map;

/**
 * Failed logins delayed (M6 plan A-19): after a role's failed proof, its next answer, success or not, waits 100 ms,
 * doubling with each failure in a row up to 10 s, and a success clears it. Per role, since a peer's address is not
 * known (G2). An unknown name is throttled as a known one is, so the delay tells nothing. Times are the caller's, in
 * nanoseconds, so a test can drive them. Not thread-safe: {@link Sessions}' thread alone uses it.
 */
final class Throttle {

    static final long FIRST = 100_000_000L;
    static final long MOST = 10_000_000_000L;

    /** At most this many names are remembered; the oldest is forgotten past it. */
    static final int NAMES = 100_000;

    private record State(int failures, long until) {
    }

    private final Map<String, State> names = new java.util.LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, State> e) {
            return size() > NAMES;
        }
    };

    /** When an answer for {@code name} may be sent: now, or later while it is throttled. */
    long due(String name, long now) {
        State s = names.get(name);
        return s == null ? now : Math.max(now, s.until);
    }

    /** A proof for {@code name} failed, answered at {@code at}: the next waits longer. */
    void failed(String name, long at) {
        State s = names.get(name);
        int failures = s == null ? 1 : s.failures + 1;
        long delay = Math.min(MOST, FIRST << Math.min(failures - 1, 20));
        names.put(name, new State(failures, at + delay));
    }

    /** A proof for {@code name} succeeded: it is no longer throttled. */
    void succeeded(String name) {
        names.remove(name);
    }

    /** How many names are remembered. */
    int size() {
        return names.size();
    }
}
