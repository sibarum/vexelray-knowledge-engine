package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import dev.vexelray.runtime.link.Peer;
import sibarum.atchung.Topic;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The client of {@code peer}'s session has been away for as long as it may (slice 7 plan §6.6): sent by the timer set as
 * its link dropped. {@code drop} says which drop, since it may have come back and gone again meanwhile.
 */
@IntrabufMessage(name = "knowledge.SessionDue")
public record SessionDue(Peer peer, long drop) {

    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<SessionDue> TOPIC = Topic.edge(SessionDue.class);
}
