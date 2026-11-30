package dev.vexelray.knowledge.testkit.shop;

import dev.vexelray.knowledge.api.Json;
import dev.vexelray.knowledge.api.entity.Entity;
import dev.vexelray.knowledge.api.entity.Id;
import dev.vexelray.knowledge.api.entity.Nullable;
import dev.vexelray.knowledge.api.entity.Ref;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Every kind of component, for the codec's round trips. */
@Entity
public record Everything(@Id Ref<Everything> id, boolean b, @Nullable Boolean nb, int i, @Nullable Integer ni, long l,
                         double d, String s, @Nullable byte[] bytes, @Nullable UUID uuid, @Nullable Instant at,
                         @Nullable BigDecimal dec, @Nullable Json json, @Nullable dev.vexelray.knowledge.api.Id raw,
                         @Nullable List<Integer> ints, @Nullable List<byte[]> blobs, @Nullable Currency currency,
                         Outer outer) {

    /** An embedded record holding another. */
    public record Outer(String label, Inner inner) {
    }

    public record Inner(@Nullable Long n, @Nullable List<String> words) {
    }
}
