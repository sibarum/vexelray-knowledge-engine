package dev.vexelray.knowledge.wire;

import dev.vexelray.runtime.api.IdempotencyKey;
import sibarum.atchung.Topic;
import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * A request refused, with {@code EngineException}'s text and a kind: {@code refused}, {@code unknown} (a
 * resend after the idempotency window), {@code too old} (a feed from before its window), {@code deadline}, {@code link lost} or
 * {@code denied} (a privilege lacking: {@code AccessDenied}, M6). One of kind {@code write refused} has the outcome that
 * refused it, a claim or a conflict ({@code WriteRefused}, slice 6); any other has none. {@code not leader} and {@code in
 * doubt} are {@code NotLeader}, the second of a commit that may yet be committed (slice 7).
 */
@IntrabufMessage(name = "knowledge.wire.Refused", compat = Compat.FULL)
public record Refused(@IdempotencyKey long id, String kind, String message, OutcomeSpec outcome) {

    public static final Topic<Refused> TOPIC = Topic.edge(Refused.class);
}
