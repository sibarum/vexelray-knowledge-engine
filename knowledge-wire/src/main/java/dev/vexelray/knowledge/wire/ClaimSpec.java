package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.Field;
import sibarum.intrabuf.annotation.IntrabufMessage;

import java.util.List;

/**
 * What a priority transaction claims as it begins: {@code Claim}. Its kind is {@code rows} (the rows {@code ids}),
 * {@code table} (no IDs) or {@code subtree} (one, its root).
 */
@IntrabufMessage(name = "knowledge.wire.ClaimSpec", compat = Compat.FULL)
public record ClaimSpec(String kind, String table, @Field(nonNull = true) List<byte[]> ids) {
}
