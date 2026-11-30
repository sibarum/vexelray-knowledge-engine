package dev.vexelray.knowledge.testkit.graph;

import dev.vexelray.knowledge.api.entity.Graph;

/** People, reports and who authored them; an authorship is a node too, since a dispute targets it. */
@Graph(nodes = {Person.class, Report.class, Authored.class},
       edges = {Authored.class, Knows.class, Disputes.class},
       references = "Report.cites",
       aliases = @Graph.Alias(label = "Report.cites", as = "cites"))
public interface Org {
}
