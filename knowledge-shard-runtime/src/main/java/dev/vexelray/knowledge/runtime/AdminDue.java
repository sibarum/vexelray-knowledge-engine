package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import sibarum.atchung.Topic;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Says to {@link Sessions} that the shard's daemons run, so the first admin may be committed now (M6, A-11): sent by
 * its timer from its start hook, since a commit cannot end while the runtime is still starting.
 *
 * @param attempt always 0; a record needs a field
 */
@IntrabufMessage(name = "knowledge.AdminDue")
public record AdminDue(int attempt) {

    @Local
    @TopicKind(TopicKind.Kind.EDGE)
    public static final Topic<AdminDue> TOPIC = Topic.edge(AdminDue.class);
}
