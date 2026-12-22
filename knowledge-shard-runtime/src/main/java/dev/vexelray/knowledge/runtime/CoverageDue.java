package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import dev.vexelray.runtime.link.Peer;
import sibarum.atchung.Topic;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Request {@code id} of {@code peer}, which waits for an embedding version's coverage, may go on (slice 6 plan P-13):
 * sent when the wait is over, and by the timer when it has lasted long enough, whichever comes first. {@link Sessions}
 * holds the request; this only says when.
 */
@IntrabufMessage(name = "knowledge.CoverageDue")
public record CoverageDue(Peer peer, long id) {

    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<CoverageDue> TOPIC = Topic.edge(CoverageDue.class);
}
