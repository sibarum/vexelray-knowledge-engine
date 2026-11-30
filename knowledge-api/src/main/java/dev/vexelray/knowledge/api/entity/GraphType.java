package dev.vexelray.knowledge.api.entity;

import dev.vexelray.knowledge.api.GraphDef;

/**
 * A graph declared with {@link Graph @Graph}, as its generated metamodel holds it ({@code Org_.TYPE}), for
 * {@code Engine.register} through the package's {@link Schema}.
 */
public interface GraphType {

    /** The graph's definition. */
    GraphDef graph();
}
