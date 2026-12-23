package dev.vexelray.knowledge.client;

import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import sibarum.atchung.Topic;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Has {@link ClientLink} see whether calls have waited long for a server: sent by its timer while it is not logged in.
 *
 * @param times how often it has said so since the link was lost
 */
@IntrabufMessage(name = "knowledge.client.Waited")
public record Waited(int times) {

    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<Waited> TOPIC = Topic.edge(Waited.class);
}
