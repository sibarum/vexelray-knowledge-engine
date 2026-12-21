package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import dev.vexelray.runtime.link.Peer;
import sibarum.atchung.Topic;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * The answer to {@code peer}'s proof may now be sent (M6 plan A-19): sent by the timer once a throttled login has
 * waited. {@link Sessions} holds the answer; this only says when.
 */
@IntrabufMessage(name = "knowledge.LoginDue")
public record LoginDue(Peer peer) {

    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<LoginDue> TOPIC = Topic.edge(LoginDue.class);
}
