package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Timestamp;

import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The claims priority transactions hold (slice 6 plan §6.2): the model's {@code State.claims}. While a claim stands,
 * no other transaction's commit writes a key it covers ({@code claimed_untouched}), and two owners' claims never cover
 * a common key where either is to write ({@code claims_exclusive}).
 *
 * <p>In memory only, so a crash ends them all. {@link Sequencer} alone changes them, under its lock (plan §9, guard 1).
 *
 * <p>Few transactions hold claims at once, so each owner has its own spans: per object and kind, disjoint half-open
 * ranges of keys in order, a single key {@code k} being {@code [k, k 0x00)}. Every question is then one lookup per
 * owner, however many keys it has claimed.
 */
final class Claims {

    /** A claim in the way: a key it covers, or where it begins, and when it was made. */
    record InTheWay(byte[] key, Timestamp since) {
    }

    /** Where a span ends ({@code null} for the end of the object), and when it was claimed. */
    private record End(byte[] to, Timestamp since) {
    }

    private record Place(int objectId, ClaimRequest.Kind kind) {
    }

    private final Map<Long, Map<Place, TreeMap<byte[], End>>> owners = new LinkedHashMap<>();

    /** Whether nobody holds a claim: the one question a commit costs when there are none. */
    boolean isEmpty() {
        return owners.isEmpty();
    }

    /** Whether {@code owner} holds a claim: the model's {@code holding}. */
    boolean holding(long owner) {
        return owner != 0 && owners.containsKey(owner);
    }

    /**
     * A claim of another owner than {@code owner} that a write of {@code key} would meet, of either kind, or
     * {@code null}: the model's {@code claimed}.
     */
    InTheWay claimed(long owner, int objectId, byte[] key) {
        return inTheWay(owner, new ClaimRequest.Want(new CommitRequest.KeyRead(objectId, key),
                ClaimRequest.Kind.WRITE));
    }

    /**
     * A claim of another owner that {@code want} clashes with, or {@code null}: the model's {@code Claim.clash}. A claim
     * to write clashes with any, a hold only with one to write.
     */
    InTheWay inTheWay(long owner, ClaimRequest.Want want) {
        return inTheWay(owner, want, java.util.Set.of());
    }

    /** The same, passing over the claims of {@code ending}. */
    InTheWay inTheWay(long owner, ClaimRequest.Want want, java.util.Set<Long> ending) {
        Span s = span(want.item());
        for (Map.Entry<Long, Map<Place, TreeMap<byte[], End>>> o : owners.entrySet()) {
            if (o.getKey() == owner || ending.contains(o.getKey())) {
                continue;
            }
            for (ClaimRequest.Kind kind : ClaimRequest.Kind.values()) {
                if (want.kind() == ClaimRequest.Kind.HOLD && kind == ClaimRequest.Kind.HOLD) {
                    continue;
                }
                TreeMap<byte[], End> spans = o.getValue().get(new Place(s.objectId, kind));
                InTheWay found = spans == null ? null : overlap(spans, s);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** Whether {@code owner}'s claims to write cover {@code want}, or its holds do and it is only a hold. */
    boolean covers(long owner, ClaimRequest.Want want) {
        Map<Place, TreeMap<byte[], End>> mine = owners.getOrDefault(owner, Map.of());
        Span s = span(want.item());
        return covered(mine.get(new Place(s.objectId, ClaimRequest.Kind.WRITE)), s)
                || want.kind() == ClaimRequest.Kind.HOLD
                && covered(mine.get(new Place(s.objectId, ClaimRequest.Kind.HOLD)), s);
    }

    /** Adds {@code owner}'s claims, which {@link #inTheWay} found nothing against. */
    void grant(long owner, List<ClaimRequest.Want> wants, Timestamp now) {
        for (ClaimRequest.Want w : wants) {
            Span s = span(w.item());
            if (s.isEmpty()) {
                continue;
            }
            add(owners.computeIfAbsent(owner, o -> new HashMap<>())
                    .computeIfAbsent(new Place(s.objectId, w.kind()), p -> new TreeMap<>(Arrays::compareUnsigned)),
                    s, now);
        }
    }

    /** Drops {@code owner}'s claims, if it has any. */
    void release(long owner) {
        owners.remove(owner);
    }

    // ---- spans ----

    private record Span(int objectId, byte[] from, byte[] to) {
        boolean isEmpty() {
            return to != null && Arrays.compareUnsigned(from, to) >= 0;
        }
    }

    private static Span span(CommitRequest.ReadItem item) {
        return switch (item) {
            case CommitRequest.KeyRead(int o, byte[] k) -> new Span(o, k, Arrays.copyOf(k, k.length + 1));
            case CommitRequest.RangeRead(int o, byte[] from, byte[] to) -> new Span(o, from, to);
        };
    }

    /** Whether a span ending at {@code to} ends after {@code key}. */
    private static boolean endsAfter(byte[] to, byte[] key) {
        return to == null || Arrays.compareUnsigned(to, key) > 0;
    }

    /** Whether every key of {@code s} is in one of {@code spans}. */
    private static boolean covered(TreeMap<byte[], End> spans, Span s) {
        if (s.isEmpty()) {
            return true;
        }
        if (spans == null) {
            return false;
        }
        for (byte[] at = s.from; at != null && endsAfter(s.to, at); ) {
            Map.Entry<byte[], End> e = spans.floorEntry(at);
            if (e == null || !endsAfter(e.getValue().to, at)) {
                return false;
            }
            at = e.getValue().to;
        }
        return true;
    }

    /** The first of {@code spans} that shares a key with {@code s}. */
    private static InTheWay overlap(TreeMap<byte[], End> spans, Span s) {
        if (s.isEmpty()) {
            return null;
        }
        Map.Entry<byte[], End> before = spans.floorEntry(s.from);
        if (before != null && endsAfter(before.getValue().to, s.from)) {
            return new InTheWay(s.from, before.getValue().since);
        }
        Map.Entry<byte[], End> after = spans.higherEntry(s.from);
        if (after != null && endsAfter(s.to, after.getKey())) {
            return new InTheWay(after.getKey(), after.getValue().since);
        }
        return null;
    }

    /** Adds the parts of {@code s} not covered yet, so spans stay disjoint and a key keeps its first claim's time. */
    private static void add(TreeMap<byte[], End> spans, Span s, Timestamp now) {
        byte[] at = s.from;
        Map.Entry<byte[], End> before = spans.floorEntry(at);
        if (before != null && endsAfter(before.getValue().to, at)) {
            at = before.getValue().to;
        }
        while (at != null && endsAfter(s.to, at)) {
            Map.Entry<byte[], End> next = spans.ceilingEntry(at);
            if (next == null || !endsAfter(s.to, next.getKey())) {
                spans.put(at, new End(s.to, now));
                return;
            }
            if (Arrays.compareUnsigned(at, next.getKey()) < 0) {
                spans.put(at, new End(next.getKey(), now));
            }
            at = next.getValue().to;
        }
    }
}
