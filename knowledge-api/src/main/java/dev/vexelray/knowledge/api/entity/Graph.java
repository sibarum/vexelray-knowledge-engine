package dev.vexelray.knowledge.api.entity;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Declares a graph on an interface (slice 3 plan §7.2): its node types, its edge types and the references that are
 * edges. {@code knowledge-processor} checks it and generates {@code <Interface>_}, holding the graph's
 * {@link GraphType} as {@code TYPE} and an {@link EdgeLabel} per label, and the package's {@link Schema} lists it.
 *
 * <pre>{@code
 * @Graph(nodes = {Person.class, Team.class, Report.class},
 *        edges = {Authored.class, Knows.class},
 *        references = {"Person.team"})
 * interface Org {}
 * }</pre>
 *
 * <p>An edge type's label is its table's name, a reference's {@code <table>.<column>}; {@link #aliases} renames
 * either. Every edge's and reference's ends must be among the nodes; an edge type is a node only if listed as one.
 */
@Documented
@Retention(RetentionPolicy.CLASS)
@Target(ElementType.TYPE)
public @interface Graph {

    /** The graph's name; by default the interface's simple name in snake case. */
    String name() default "";

    /** The node types: {@link Entity @Entity} or {@link Edge @Edge} records. */
    Class<?>[] nodes();

    /** The edge types: {@link Edge @Edge} records. */
    Class<?>[] edges() default {};

    /** The references that are edges, each {@code <NodeType>.<component>}, the type's simple name. */
    String[] references() default {};

    /** Shorter names for labels. */
    Alias[] aliases() default {};

    /**
     * A label's alias.
     *
     * @see Graph#aliases()
     */
    @Documented
    @Retention(RetentionPolicy.CLASS)
    @Target({})
    @interface Alias {

        /** The label: an edge type's simple name, or a reference as {@link Graph#references()} names it. */
        String label();

        /** Its name in the graph, and its field in the metamodel. */
        String as();
    }
}
