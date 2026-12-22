package dev.vexelray.knowledge.txn;

import dev.vexelray.knowledge.api.Outcome;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.storage.log.CommitRecord;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Slice 1 plan §8.1a: seeded histories of clock ticks, reads, batches and forces, run through the Lean model
 * ({@code proofs/Differential.lean}, which calls {@code Model.lean}'s own {@code prepare}, {@code serve} and
 * {@code publish}) and through the Java sequencer on a real version store. Every outcome, every read's result and
 * every final log must match. Since slice 5, changefeeds too: each opened on the sequencer's {@link FeedLog} at some
 * point of the history, replaying the log as it was then and taking each later batch, must give what
 * {@code Feed.lean}'s {@code feed} of the model's log gives, the seam composed as {@code feed_seam} composes it, and
 * stand at the applied watermark {@code canRead} allows. Since slice 6, claims too: asked for as a transaction begins and
 * later, released, and commits under them, many past their deadline.
 *
 * <p>How they cross: a line-based text format (documented in {@code Differential.lean}); the Lean side runs under
 * {@code lake env lean --run}, which interprets the model from the built proofs without compiling Mathlib natively.
 * The rank clamp δ is off here, since the model ranks by the raw stamp; the clamp has its own test.
 *
 * <p>Runs only with {@code -Dknowledge.lean=<path to proofs/>} and a built proofs project ({@code lake build}).
 * {@code -Dknowledge.differential.histories=N} sets how many (default 2,000), {@code -Dknowledge.differential.seed}
 * the first seed, {@code -Dknowledge.lean.lake} the lake executable.
 */
final class DifferentialTest {

    static final long X = 10;
    static final long W = 30;

    @Test
    void theSequencerDoesWhatTheLeanModelDoes() throws Exception {
        String proofs = System.getProperty("knowledge.lean");
        Assumptions.assumeTrue(proofs != null, "set -Dknowledge.lean=<path to proofs/> to run against the model");
        int count = Integer.getInteger("knowledge.differential.histories", 2_000);
        long seed = Long.getLong("knowledge.differential.seed", 0L);

        List<List<String>> histories = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            histories.add(history(new Random(seed + i)));
        }
        List<List<String>> lean = runLean(Path.of(proofs), histories);
        assertEquals(count, lean.size(), "the model answered a different number of histories");
        int decided = 0;
        int served = 0;
        int fed = 0;
        int granted = 0;
        int refused = 0;
        int claimed = 0;
        int[] late = new int[1];
        for (int i = 0; i < count; i++) {
            List<String> java = runJava(histories.get(i), late);
            if (!java.equals(lean.get(i))) {
                fail("history " + i + " (seed " + (seed + i) + ") differs.\ninput:\n" + String.join("\n", histories.get(i))
                        + "\nlean:\n" + String.join("\n", lean.get(i)) + "\njava:\n" + String.join("\n", java));
            }
            decided += (int) java.stream().filter(l -> l.startsWith("decided")).count();
            served += (int) java.stream().filter(l -> l.startsWith("served")).count();
            granted += (int) java.stream().filter(l -> l.equals("granted")).count();
            refused += (int) java.stream().filter(l -> l.equals("refused")).count();
            claimed += (int) java.stream().filter(l -> l.startsWith("decided") && l.contains("=l")).count();
            fed += (int) java.stream().filter(l -> l.startsWith("fed") && l.contains("@")).count();
        }
        assertTrue(decided > count * 3 && served > count && fed > count / 2, "too little exercised: " + decided
                + " batches, " + served + " reads served, " + fed + " feeds read with something in them");
        String claims = granted + " claims granted, " + refused + " refused, " + claimed + " batches with a commit"
                + " refused as claimed, " + late[0] + " commits accepted past their deadline";
        System.out.println("[differential] " + count + " histories: " + claims);
        assertTrue(granted > count / 2 && refused > count / 10 && claimed > count / 10 && late[0] > count / 40,
                "too little exercised: " + claims);
    }

    /** A random history: ticks, reads (some above the clock, some at timestamps in flight), batches, forces, and
     * changefeeds subscribed and read. */
    static List<String> history(Random r) {
        List<String> h = new ArrayList<>();
        h.add("config " + X + " " + W);
        long clock = 0;
        long nextId = 0;
        List<Long> idems = new ArrayList<>();
        boolean inFlight = false;
        int feeds = 0;
        long high = 0;                              // at or above the model's clock, without trusted stamps
        long[] began = new long[4];                 // when each owner last asked for claims, and a key it asked for
        long[] asked = {-1, -1, -1, -1};
        for (int step = 0; step < 30; step++) {
            int a = r.nextInt(12);
            if (step == 29 && feeds > 0) {
                h.add("feed " + r.nextInt(feeds));     // always one read at the end
            } else if (a == 10) {
                // As a transaction begins, or later with its snapshot. Few owners and keys, so they meet.
                int owner = 1 + r.nextInt(3);
                StringBuilder c = new StringBuilder("claim " + owner + " "
                        + (r.nextBoolean() ? "-" : Math.max(0, clock - r.nextInt(6))));
                for (int k = 0; k < 1 + r.nextInt(2); k++) {
                    long lo = r.nextInt(5);
                    began[owner] = high;
                    asked[owner] = lo;
                    c.append(r.nextInt(3) == 0 ? " h" : " w").append(lo);
                    if (r.nextInt(3) == 0) {
                        c.append('-').append(lo + r.nextInt(3));
                    }
                }
                h.add(c.toString());
            } else if (a == 11) {
                if (r.nextBoolean()) {
                    h.add("release " + (1 + r.nextInt(3)));
                }
            } else if (a < 2) {
                long d = r.nextInt(8) == 0 ? X + r.nextInt(4) : r.nextInt(4);   // sometimes past every deadline
                h.add("tick " + d);
                clock += d;
                high += d;
            } else if (a < 4) {
                // Mostly at or below the clock, sometimes at timestamps in flight or above it, which must wait.
                long t = r.nextInt(4) == 0 ? clock + r.nextInt(2) : Math.max(0, clock - 2 - r.nextInt(8));
                if (r.nextBoolean()) {
                    h.add("readkey " + r.nextInt(5) + " " + t);
                } else {
                    long lo = r.nextInt(5);
                    h.add("readrange " + lo + " " + (lo + r.nextInt(3)) + " " + t);
                }
            } else if (a < 8) {
                int n = 1 + r.nextInt(4);
                h.add("prepare " + n);
                for (int i = 0; i < n; i++) {
                    long idem = !idems.isEmpty() && r.nextInt(5) == 0 ? idems.get(r.nextInt(idems.size())) : 100 + nextId;
                    idems.add(idem);
                    int owner = 1 + r.nextInt(3);
                    if (asked[owner] >= 0 && r.nextInt(4) == 0) {
                        // A priority transaction that writes what it claimed, at the snapshot it took after.
                        h.add("commit " + nextId++ + " " + idem + " " + began[owner] + " " + began[owner] + " 0 1 "
                                + asked[owner] + " o" + owner);
                        continue;
                    }
                    boolean trusted = r.nextInt(4) == 0;
                    long snapshot = Math.max(0, clock - r.nextInt((int) X + 3));
                    long stamp = trusted ? Math.max(0, clock - 5 + r.nextInt(9)) : clock;
                    StringBuilder c = new StringBuilder("commit " + nextId++ + " " + idem + " " + snapshot + " "
                            + stamp + " " + (trusted ? 1 : 0) + " " + (r.nextInt(8) == 0 ? 1 : 0));
                    for (int k = 0; k < 1 + r.nextInt(2); k++) {
                        c.append(' ').append(r.nextInt(5));
                    }
                    // Guards (slice 2 §7.4): a key, as a reference guards its target, or a range, as a delete
                    // guards its referrers.
                    for (int k = r.nextInt(3) == 0 ? 1 + r.nextInt(2) : 0; k > 0; k--) {
                        long lo = r.nextInt(5);
                        c.append(" g").append(lo);
                        if (r.nextBoolean()) {
                            c.append('-').append(lo + r.nextInt(3));
                        }
                    }
                    if (r.nextInt(3) == 0) {
                        c.append(" o").append(1 + r.nextInt(3));
                    }
                    h.add(c.toString());
                }
                inFlight = true;
                // The model's clock moves with the stamps; the generator only needs it roughly.
                clock += 2;
                high += n;
            } else if (a == 8 && (feeds == 0 || r.nextBoolean())) {
                h.add("subscribe " + feeds++ + " " + Math.max(0, clock - r.nextInt(8)));
            } else if (a == 8) {
                h.add("feed " + r.nextInt(feeds));
            } else if (inFlight) {
                h.add("publish");
                inFlight = false;
            }
        }
        h.add("end");
        return h;
    }

    /** Runs a history through the Java sequencer, printing what {@code Differential.lean} prints. */
    static List<String> runJava(List<String> history, int[] late) throws IOException {
        List<String> out = new ArrayList<>();
        Bench b = null;
        List<String> log = new ArrayList<>();
        List<String> inFlight = new ArrayList<>();
        FeedLog feeds = null;
        Map<Long, FeedLog.Tap> taps = new HashMap<>();
        Map<Long, Long> starts = new HashMap<>();
        Map<Long, List<String>> given = new HashMap<>();
        try {
            for (int i = 0; i < history.size(); i++) {
                String[] w = history.get(i).split(" ");
                switch (w[0]) {
                    case "config" -> {
                        b = new Bench(Long.parseLong(w[1]), Long.parseLong(w[2]), Long.MAX_VALUE);
                        Bench bench = b;
                        feeds = new FeedLog(b.store, b.sequencer::appliedWatermark, bench.clock::value,
                                FeedSettings.DEFAULT, Timestamp.ZERO);
                        b.sequencer.applied(feeds::applied);
                        b.sequencer.wakeups(() -> { }, feeds::published);
                    }
                    case "tick" -> b.clock.advance(Long.parseLong(w[1]));
                    case "readkey" -> out.add(read(b, Long.parseLong(w[1]), Long.parseLong(w[1]), Long.parseLong(w[2]),
                            new CommitRequest.KeyRead(Bench.OBJECT, Bench.key(Long.parseLong(w[1])))));
                    case "readrange" -> {
                        long lo = Long.parseLong(w[1]);
                        long hi = Long.parseLong(w[2]);
                        out.add(read(b, lo, hi, Long.parseLong(w[3]),
                                new CommitRequest.RangeRead(Bench.OBJECT, Bench.key(lo), Bench.key(hi + 1))));
                    }
                    case "prepare" -> {
                        int n = Integer.parseInt(w[1]);
                        List<CommitRequest> batch = new ArrayList<>();
                        long now = b.clock.value();
                        for (int k = 1; k <= n; k++) {
                            String[] c = history.get(i + k).split(" ");
                            List<Long> keys = new ArrayList<>();
                            List<long[]> guards = new ArrayList<>();
                            long owner = 0;
                            for (int j = 7; j < c.length; j++) {
                                if (c[j].startsWith("g")) {
                                    String[] g = c[j].substring(1).split("-");
                                    guards.add(g.length == 1 ? new long[] {Long.parseLong(g[0])}
                                            : new long[] {Long.parseLong(g[0]), Long.parseLong(g[1])});
                                } else if (c[j].startsWith("o")) {
                                    owner = Long.parseLong(c[j].substring(1));
                                } else {
                                    keys.add(Long.parseLong(c[j]));
                                }
                            }
                            batch.add(Bench.commit(owner, Long.parseLong(c[1]), Long.parseLong(c[2]), Long.parseLong(c[3]),
                                    Long.parseLong(c[4]), c[5].equals("1"), c[6].equals("1"), guards,
                                    keys.stream().mapToLong(Long::longValue).toArray()));
                        }
                        i += n;
                        List<String> line = new ArrayList<>();
                        for (Sequencer.Decided d : b.sequencer.prepare(batch)) {
                            Outcome o = d.outcome() instanceof Outcome.Duplicate(Outcome original) ? original : d.outcome();
                            line.add(d.request().txnId() + "=" + show(o));
                            if (!(d.outcome() instanceof Outcome.Duplicate) && o instanceof Outcome.Committed(var ts)) {
                                inFlight.add(d.request().txnId() + "@" + ts.wallMicros());
                                if (d.request().snapshot().wallMicros() + X <= now) {
                                    late[0]++;
                                }
                            }
                        }
                        out.add("decided " + String.join(" ", line));
                    }
                    case "claim" -> {
                        List<ClaimRequest.Want> wants = new ArrayList<>();
                        for (int j = 3; j < w.length; j++) {
                            String[] g = w[j].substring(1).split("-");
                            long[] item = g.length == 1 ? new long[] {Long.parseLong(g[0])}
                                    : new long[] {Long.parseLong(g[0]), Long.parseLong(g[1])};
                            wants.add(w[j].startsWith("w") ? Bench.write(item) : Bench.hold(item));
                        }
                        out.add(b.ask(b.claim(Long.parseLong(w[1]), w[2].equals("-") ? null : Long.valueOf(w[2]),
                                wants.toArray(ClaimRequest.Want[]::new)))
                                instanceof ClaimRequest.Grant.Granted ? "granted" : "refused");
                    }
                    case "release" -> b.release(Long.parseLong(w[1]));
                    case "publish" -> {
                        b.sequencer.publish();
                        log.addAll(inFlight);
                        inFlight.clear();
                    }
                    case "subscribe" -> {
                        long f = Long.parseLong(w[1]);
                        long t = Long.parseLong(w[2]);
                        taps.put(f, feeds.open(NatClock.ts(t)));
                        starts.put(f, t);
                        given.put(f, new ArrayList<>());
                    }
                    case "feed" -> {
                        long f = Long.parseLong(w[1]);
                        Timestamp wm = b.sequencer.appliedWatermark();
                        for (CommitRecord c : taps.get(f).take(wm, Integer.MAX_VALUE)) {
                            given.get(f).add(c.txnId() + "@" + c.commitTs().wallMicros());
                        }
                        out.add("fed " + f + " " + String.join(",", given.get(f)) + " wm="
                                + Math.max(starts.get(f), wm.wallMicros()));
                    }
                    case "end" -> out.add("end clock=" + b.clock.value() + " log=" + String.join(",", log));
                    default -> throw new IllegalArgumentException(history.get(i));
                }
            }
        } finally {
            if (b != null) {
                b.close();
            }
        }
        return out;
    }

    static String read(Bench b, long lo, long hi, long at, CommitRequest.ReadItem item) throws IOException {
        if (!b.sequencer.tryServe(item, NatClock.ts(at))) {
            return "waiting";
        }
        Map<Long, Long> seen = b.visible(lo, hi, at);
        return seen.isEmpty() ? "served" : "served " + seen.entrySet().stream()
                .map(e -> e.getKey() + ":" + e.getValue()).collect(Collectors.joining(" "));
    }

    static String show(Outcome o) {
        return switch (o) {
            case Outcome.Committed(var ts) -> "c" + ts.wallMicros();
            case Outcome.Conflict c -> "x";
            case Outcome.DeadlineExceeded d -> "e";
            case Outcome.Claimed c -> "l";
            default -> throw new IllegalStateException(o.toString());
        };
    }

    /** Runs every history through the model in one Lean process; its output split per history at each {@code end}. */
    static List<List<String>> runLean(Path proofs, List<List<String>> histories) throws Exception {
        Path input = Files.createTempFile("histories", ".txt");
        try {
            Files.writeString(input, histories.stream().map(h -> String.join("\n", h)).collect(Collectors.joining("\n"))
                    + "\n", StandardCharsets.UTF_8);
            String lake = System.getProperty("knowledge.lean.lake", "lake");
            Process p = new ProcessBuilder(lake, "env", "lean", "--run", "Differential.lean")
                    .directory(proofs.toFile())
                    .redirectInput(input.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            CompletableFuture<String> stdout = CompletableFuture.supplyAsync(() -> {
                try {
                    return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            });
            if (!p.waitFor(20, TimeUnit.MINUTES)) {
                p.destroyForcibly();
                fail("the Lean model did not finish");
            }
            assertEquals(0, p.exitValue(), "the Lean model failed");
            List<List<String>> out = new ArrayList<>();
            List<String> current = new ArrayList<>();
            for (String line : stdout.get().split("\r?\n")) {
                if (line.startsWith("decided") || line.startsWith("served") || line.startsWith("fed ")
                        || line.equals("waiting") || line.equals("granted") || line.equals("refused")) {
                    current.add(line);
                } else if (line.startsWith("end clock=")) {
                    current.add(line);
                    out.add(current);
                    current = new ArrayList<>();
                }
            }
            return out;
        } finally {
            Files.deleteIfExists(input);
            OutputStream unused = OutputStream.nullOutputStream();
            unused.close();
        }
    }
}
