package dev.vexelray.knowledge.testkit;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.PriorityQueue;
import java.util.Random;
import java.util.Set;

/**
 * Links between replicas for a simulated cluster (slice 7 plan §6.9), on one thread and from one random source: what is
 * sent may be lost, late, repeated or out of order, and any direction between two replicas may be cut. Time is what the
 * caller says it is.
 *
 * @param <M> the messages
 */
public final class SimulatedNetwork<M> {

    private record Flying<M>(long at, long order, int from, int to, M message) {
    }

    private final Random random;
    private final PriorityQueue<Flying<M>> flying = new PriorityQueue<>((a, b) ->
            a.at != b.at ? Long.compare(a.at, b.at) : Long.compare(a.order, b.order));
    private final Set<Long> cut = new HashSet<>();
    private long order;
    private double loss;
    private double repeat;
    private double late;
    private int delay = 1;
    private int longDelay = 1;
    private long lost;
    private long delivered;

    public SimulatedNetwork(Random random) {
        this.random = random;
    }

    /**
     * How it behaves from now on.
     *
     * @param loss      the share of messages lost
     * @param repeat    the share delivered twice
     * @param late      the share that takes up to {@code longDelay} rather than up to {@code delay}
     * @param delay     milliseconds, at least 1
     * @param longDelay milliseconds, at least 1
     */
    public void faults(double loss, double repeat, double late, int delay, int longDelay) {
        this.loss = loss;
        this.repeat = repeat;
        this.late = late;
        this.delay = delay;
        this.longDelay = longDelay;
    }

    /** Joins every link again. */
    public void heal() {
        cut.clear();
    }

    /** Cuts what goes from {@code from} to {@code to}; the other direction is as it was. */
    public void cut(int from, int to) {
        cut.add((long) from << 32 | to);
    }

    /** Cuts all links between one side and the rest of {@code all}. */
    public void part(List<Integer> all, Set<Integer> side) {
        for (int a : all) {
            for (int b : all) {
                if (side.contains(a) != side.contains(b)) {
                    cut(a, b);
                }
            }
        }
    }

    public void send(long now, int from, int to, M message) {
        int copies = random.nextDouble() < loss ? 0 : random.nextDouble() < repeat ? 2 : 1;
        lost += copies == 0 ? 1 : 0;
        for (int i = 0; i < copies; i++) {
            int takes = 1 + random.nextInt(random.nextDouble() < late ? longDelay : delay);
            flying.add(new Flying<>(now + takes, order++, from, to, message));
        }
    }

    /** The messages that have arrived by {@code now}, in order. One whose link is cut as it arrives is lost. */
    public List<M> arrived(long now) {
        List<M> out = new ArrayList<>();
        while (!flying.isEmpty() && flying.peek().at <= now) {
            Flying<M> f = flying.poll();
            if (cut.contains((long) f.from << 32 | f.to)) {
                lost++;
            } else {
                delivered++;
                out.add(f.message);
            }
        }
        return out;
    }

    public long lost() {
        return lost;
    }

    public long delivered() {
        return delivered;
    }

    @Override
    public String toString() {
        return flying.size() + " on their way, cut " + Arrays.toString(cut.stream().map(c -> (c >> 32) + ">" + (int) (long) c)
                .sorted().toArray());
    }
}
