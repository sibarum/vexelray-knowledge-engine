package dev.vexelray.knowledge.api.security;

import dev.vexelray.knowledge.api.EngineException;

/**
 * A request its role holds no grant for (M6 plan §6.4): reading a column without {@code SELECT}, writing a table
 * without {@code INSERT}, {@code UPDATE} or {@code DELETE}, or changing a table it does not own. Only for an object the
 * role may see: one it may not see is absent, and refused as "no table" (A-20).
 */
public final class AccessDenied extends EngineException {

    public AccessDenied(String message) {
        super(message);
    }
}
