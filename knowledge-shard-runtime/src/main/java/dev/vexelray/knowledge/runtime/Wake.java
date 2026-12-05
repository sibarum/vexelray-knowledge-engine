package dev.vexelray.knowledge.runtime;

import dev.vexelray.runtime.api.Local;
import dev.vexelray.runtime.api.TopicKind;
import sibarum.atchung.Topic;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Work is waiting for the step named {@code step} (slice R plan R-5, §6.2): what the shard's {@code Wakeup}, a step
 * daemon reporting more work, and the timer's ticks send. A state keyed by step name, so a burst of wakes for one step
 * collapses into the latest and a mailbox never fills; each step daemon hears only its own key.
 *
 * <p>Local to the shard's runtime: a wake names a step of this runtime's {@code Shard}, and never crosses a link. An
 * intrabuf record all the same, as everything a daemon hears is. Its kind is said with {@code @TopicKind}, since a
 * runtime in another module reads this record as a class file, which keeps no initializer.
 */
@IntrabufMessage(name = "knowledge.Wake")
public record Wake(String step) {

    @Local
    @TopicKind(TopicKind.Kind.KEYED_STATE)
    public static final Topic<Wake> TOPIC = Topic.state(Wake.class, Wake::step);
}
