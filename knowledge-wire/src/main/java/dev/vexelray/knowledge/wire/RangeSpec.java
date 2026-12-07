package dev.vexelray.knowledge.wire;

import sibarum.intrabuf.Compat;
import sibarum.intrabuf.annotation.IntrabufMessage;

/**
 * Which entries of an index a scan covers: {@code KeyRange}. Its kind is {@code all}, {@code equal} (the values in
 * {@code from}), {@code range} (either bound null for open) or {@code prefix}.
 */
@IntrabufMessage(name = "knowledge.wire.RangeSpec", compat = Compat.FULL)
public record RangeSpec(String kind, RowBytes from, boolean fromInclusive, RowBytes to, boolean toInclusive,
                        String prefix) {
}
