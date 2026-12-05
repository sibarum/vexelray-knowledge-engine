package dev.vexelray.knowledge.vector;

import dev.vexelray.knowledge.api.Id;
import dev.vexelray.knowledge.api.Timestamp;
import dev.vexelray.knowledge.api.vector.ScoreMode;
import dev.vexelray.knowledge.api.vector.Vec;
import dev.vexelray.knowledge.time.Entropy;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.Predicate;

/**
 * An HNSW graph over one space's vectors of one entity type, for one metric (architecture.md §5.3, slice 4 plan §7.5):
 * Malkov and Yashunin's hierarchical navigable small world, with the neighbour-selection heuristic (keeping pruned
 * candidates to fill each list).
 *
 * <p><b>Nodes are versions.</b> Each is one entity's vector from the commit that wrote it ({@code from}) until the one
 * that replaced or deleted it ({@code until}); a search at snapshot S accepts only nodes visible at S. A superseded
 * node stays as routing until the graph is rebuilt ({@link #rebuilt}).
 *
 * <p><b>Distances</b> steer the graph only; a search's answers are re-scored exactly by its caller. They use the
 * reference kernels: for {@code l2}, the squared distance; for {@code cosine} and {@code l2_unit}, the squared
 * distance of the unit vectors, so a zero vector, which has no direction, is kept as an unlinked node that steers
 * nothing and is reported apart ({@link Found#unplaced}), for a query in another mode to score; for {@code dot}, the
 * augmentation of §5.3: each vector gains a dimension √(N² − ‖v‖²), N the largest norm seen when it was inserted, and
 * the query a 0, so the nearest in squared distance has the greatest dot product. N only grows; a vector longer than N
 * raises it, and nodes inserted before keep their old augmentation until a rebuild.
 *
 * <p>Levels are drawn from {@link Entropy}, so a graph built from one seed and one sequence of changes is the same
 * everywhere. Not thread-safe: its owner guards it.
 */
public final class HnswGraph implements NearestIndex {

    /** The highest level a node may have. */
    static final int MAX_LEVEL = 16;

    /** One version of one entity's vector. */
    private static final class Node {
        final Id id;
        final float[] raw;
        final float[] nav;
        final float coef;
        final float norm;
        final Timestamp from;
        Timestamp until;
        final int[][] links;
        final int[] counts;

        Node(Id id, float[] raw, float[] nav, float coef, float norm, Timestamp from, int level, int m, int m0) {
            this.id = id;
            this.raw = raw;
            this.nav = nav;
            this.coef = coef;
            this.norm = norm;
            this.from = from;
            this.links = new int[level + 1][];
            this.counts = new int[level + 1];
            for (int l = 0; l <= level; l++) {
                links[l] = new int[(l == 0 ? m0 : m) + 1];
            }
        }

        int level() {
            return links.length - 1;
        }

        boolean visibleAt(Timestamp at) {
            return from.compareTo(at) <= 0 && (until == null || until.compareTo(at) > 0);
        }
    }

    /** A node and its distance to what is being searched for. */
    private record Cand(int node, float d) {
    }

    private final ScoreMode metric;
    private final int dims;
    private final int m;
    private final int m0;
    private final int efConstruction;
    private final Entropy entropy;
    private final double levelMult;
    private final List<Node> nodes = new ArrayList<>();
    private final Map<Id, Integer> live = new HashMap<>();
    /** The unlinked nodes: zero vectors in {@code cosine} or {@code l2_unit}, which no distance places. */
    private final List<Integer> unplaced = new ArrayList<>();
    private int entry = -1;
    private int dead;
    private float maxNorm;
    private float normAtBuild;

    /**
     * An empty graph.
     *
     * @param m              neighbours per node above layer 0; 2m at layer 0
     * @param efConstruction the candidate list while inserting
     */
    public HnswGraph(ScoreMode metric, int dims, int m, int efConstruction, Entropy entropy) {
        if (m < 2 || efConstruction < m || dims < 1) {
            throw new IllegalArgumentException("HNSW m " + m + ", efConstruction " + efConstruction + ", dims " + dims);
        }
        this.metric = metric;
        this.dims = dims;
        this.m = m;
        this.m0 = 2 * m;
        this.efConstruction = efConstruction;
        this.entropy = entropy;
        this.levelMult = 1 / Math.log(m);
    }

    public ScoreMode metric() {
        return metric;
    }

    /** Every node, live or superseded. */
    public int size() {
        return nodes.size();
    }

    /** The nodes superseded or deleted, still routing. */
    public int dead() {
        return dead;
    }

    /**
     * Whether a rebuild is due, for a graph of at least 64 nodes: more than half of them ended at or before
     * {@code horizon}, so no snapshot can see them and a rebuild drops them; or, for {@code dot}, the largest norm
     * has grown by more than a tenth since the graph was built, so early nodes' augmentation is off. Dead nodes a
     * snapshot may still see do not count: rebuilding would keep them, and be due again at once.
     */
    @Override
    public boolean needsRebuild(Timestamp horizon) {
        if (nodes.size() < 64) {
            return false;
        }
        if (metric == ScoreMode.DOT && maxNorm > 1.1f * normAtBuild) {
            return true;
        }
        if (2 * dead <= nodes.size()) {
            return false;
        }
        int gone = 0;
        for (Node n : nodes) {
            if (n.until != null && n.until.compareTo(horizon) <= 0) {
                gone++;
            }
        }
        return 2 * gone > nodes.size();
    }

    // ---- changes ----

    /** Fills an empty graph: the largest norm reserved first, so a {@code dot} graph is augmented against one N. */
    @Override
    public void load(List<Version> versions) {
        float max = 0;
        for (Version v : versions) {
            max = Math.max(max, norm(v.vec()));
        }
        reserveNorm(max);
        for (Version v : versions) {
            put(v.id(), v.vec(), v.from());
        }
    }

    /** Entity {@code id}'s vector is {@code v} from {@code from}: its previous version, if any, ends there. */
    @Override
    public void put(Id id, Vec v, Timestamp from) {
        if (v.dims() != dims) {
            throw new IllegalArgumentException("a vector of " + v.dims() + " dimensions in a graph of " + dims);
        }
        remove(id, from);
        float[] raw = v.widened();
        insert(id, raw, from, null);
    }

    /** Entity {@code id} has no vector from {@code at}: its version, if any, ends there. */
    @Override
    public void remove(Id id, Timestamp at) {
        Integer i = live.remove(id);
        if (i != null) {
            nodes.get(i).until = at;
            dead++;
        }
    }

    private void insert(Id id, float[] raw, Timestamp from, Timestamp until) {
        float norm = (float) Math.sqrt(Kernels.squaredNorm(raw));
        float coef = norm == 0 ? 0 : 1f / norm;
        float[] nav = raw;
        switch (metric) {
            case COSINE, L2_UNIT -> {
                if (coef == 0) {                     // no direction, no distance: kept, but linked to nothing
                    Node n = new Node(id, raw, nav, coef, norm, from, 0, m, m0);
                    n.until = until;
                    add(n);
                    unplaced.add(nodes.size() - 1);
                    return;
                }
            }
            case DOT -> {
                maxNorm = Math.max(maxNorm, norm);
                if (normAtBuild == 0) {
                    normAtBuild = maxNorm;           // the first non-zero norm is the baseline
                }
                nav = java.util.Arrays.copyOf(raw, dims + 1);
                nav[dims] = (float) Math.sqrt(Math.max(0, (double) maxNorm * maxNorm - (double) norm * norm));
            }
            case L2 -> {
            }
        }
        int level = Math.min(MAX_LEVEL, (int) Math.floor(-Math.log(1 - entropy.nextDouble()) * levelMult));
        Node n = new Node(id, raw, nav, coef, norm, from, level, m, m0);
        n.until = until;
        int idx = add(n);
        if (entry < 0) {
            entry = idx;
            return;
        }
        int top = nodes.get(entry).level();
        int ep = entry;
        for (int l = top; l > level; l--) {
            ep = greedy(n.nav, n.coef, ep, l);
        }
        for (int l = Math.min(level, top); l >= 0; l--) {
            List<Cand> w = searchLayer(n.nav, n.coef, ep, efConstruction, l, null);
            int[] chosen = select(n.nav, n.coef, w, l == 0 ? m0 : m);
            System.arraycopy(chosen, 0, n.links[l], 0, chosen.length);
            n.counts[l] = chosen.length;
            for (int nb : chosen) {
                link(nb, idx, l);
            }
            ep = w.getFirst().node();
        }
        if (level > top) {
            entry = idx;
        }
    }

    /** Appends {@code n}, live or ended, and answers its index. */
    private int add(Node n) {
        int idx = nodes.size();
        nodes.add(n);
        if (n.until == null) {
            live.put(n.id, idx);
        } else {
            dead++;
        }
        return idx;
    }

    /** Adds {@code to} to {@code from}'s links at layer {@code l}, shrinking them by the heuristic if they overflow. */
    private void link(int from, int to, int l) {
        Node f = nodes.get(from);
        int max = l == 0 ? m0 : m;
        f.links[l][f.counts[l]++] = to;
        if (f.counts[l] <= max) {
            return;
        }
        List<Cand> cands = new ArrayList<>(f.counts[l]);
        for (int i = 0; i < f.counts[l]; i++) {
            int x = f.links[l][i];
            cands.add(new Cand(x, dist(f.nav, f.coef, nodes.get(x))));
        }
        cands.sort((a, b) -> Float.compare(a.d(), b.d()));
        int[] kept = select(f.nav, f.coef, cands, max);
        System.arraycopy(kept, 0, f.links[l], 0, kept.length);
        f.counts[l] = kept.length;
    }

    /**
     * The neighbour-selection heuristic: in order of distance, a candidate is kept if it is nearer the base than to
     * every candidate already kept; the rest fill what is left, nearest first.
     */
    private int[] select(float[] base, float baseCoef, List<Cand> sorted, int max) {
        List<Integer> kept = new ArrayList<>(max);
        List<Integer> pruned = new ArrayList<>();
        for (Cand c : sorted) {
            if (kept.size() >= max) {
                break;
            }
            Node cn = nodes.get(c.node());
            boolean good = true;
            for (int k : kept) {
                if (dist(cn.nav, cn.coef, nodes.get(k)) < c.d()) {
                    good = false;
                    break;
                }
            }
            (good ? kept : pruned).add(c.node());
        }
        for (int i = 0; i < pruned.size() && kept.size() < max; i++) {
            kept.add(pruned.get(i));
        }
        int[] out = new int[kept.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = kept.get(i);
        }
        return out;
    }

    // ---- search ----

    /** The whole beam: {@link #search(Vec, int, int, Timestamp, Predicate)} with {@code want} the beam. */
    @Override
    public Found search(Vec query, int beam, Timestamp at, Predicate<Id> accept) {
        return search(query, beam, beam, at, accept);
    }

    /**
     * Up to {@code want} entities whose vectors visible at {@code at} are nearest {@code query} in the graph's metric,
     * among those {@code accept} takes, nearest first. The beam holds {@code ef} accepted nodes, at least
     * {@code want}; nodes not accepted still steer it, so with a selective filter it widens until it has {@code ef}
     * or has visited every node it can reach ({@link Found#exhausted}). The zero vectors of a {@code cosine} or
     * {@code l2_unit} graph come apart ({@link Found#unplaced}). A zero query there has no direction, so the graph has
     * no order to give: it answers nothing, and its caller, short of {@code k}, searches flat.
     */
    public Found search(Vec query, int ef, int want, Timestamp at, Predicate<Id> accept) {
        float[] raw = query.widened();
        float norm = (float) Math.sqrt(Kernels.squaredNorm(raw));
        float coef = norm == 0 ? 0 : 1f / norm;
        float[] nav = raw;
        if (metric == ScoreMode.COSINE || metric == ScoreMode.L2_UNIT) {
            if (coef == 0) {
                return new Found(List.of(), 0, true);
            }
        } else if (metric == ScoreMode.DOT) {
            nav = java.util.Arrays.copyOf(raw, dims + 1);
        }
        List<Id> apart = new ArrayList<>();
        for (int i : unplaced) {
            Node n = nodes.get(i);
            if (n.visibleAt(at) && accept.test(n.id)) {
                apart.add(n.id);
            }
        }
        if (entry < 0) {
            return new Found(List.of(), unplaced.size(), true, apart);
        }
        int ep = entry;
        for (int l = nodes.get(entry).level(); l > 0; l--) {
            ep = greedy(nav, coef, ep, l);
        }
        int[] visited = {0};
        boolean[] exhausted = {false};
        List<Cand> found = searchLayer(nav, coef, ep, Math.max(ef, want), 0,
                n -> n.visibleAt(at) && accept.test(n.id), visited, exhausted);
        List<Id> ids = new ArrayList<>(Math.min(want, found.size()));
        for (int i = 0; i < found.size() && i < want; i++) {
            ids.add(nodes.get(found.get(i).node()).id);
        }
        return new Found(ids, visited[0] + unplaced.size(), exhausted[0], apart);
    }

    /** From {@code ep}, the nearest node at layer {@code l} by greedy descent. */
    private int greedy(float[] q, float qc, int ep, int l) {
        int cur = ep;
        float best = dist(q, qc, nodes.get(cur));
        boolean changed = true;
        while (changed) {
            changed = false;
            Node n = nodes.get(cur);
            for (int i = 0; i < n.counts[l]; i++) {
                int x = n.links[l][i];
                float d = dist(q, qc, nodes.get(x));
                if (d < best) {
                    best = d;
                    cur = x;
                    changed = true;
                }
            }
        }
        return cur;
    }

    private List<Cand> searchLayer(float[] q, float qc, int ep, int ef, int l, Predicate<Node> accept) {
        return searchLayer(q, qc, ep, ef, l, accept, new int[1], new boolean[1]);
    }

    /**
     * The beam search of one layer: up to {@code ef} accepted nodes nearest {@code q}, nearest first. Every node is a
     * candidate for steering; only accepted ones ({@code accept} null takes all) enter the result.
     */
    private List<Cand> searchLayer(float[] q, float qc, int ep, int ef, int l, Predicate<Node> accept, int[] visitedCount,
                                   boolean[] exhausted) {
        BitSet visited = new BitSet(nodes.size());
        PriorityQueue<Cand> candidates = new PriorityQueue<>((a, b) -> Float.compare(a.d(), b.d()));
        PriorityQueue<Cand> results = new PriorityQueue<>((a, b) -> Float.compare(b.d(), a.d()));
        Cand start = new Cand(ep, dist(q, qc, nodes.get(ep)));
        visited.set(ep);
        visitedCount[0]++;
        candidates.add(start);
        if (accept == null || accept.test(nodes.get(ep))) {
            results.add(start);
        }
        boolean stopped = false;
        while (!candidates.isEmpty()) {
            Cand c = candidates.poll();
            if (results.size() >= ef && c.d() > results.peek().d()) {
                stopped = true;
                break;
            }
            Node n = nodes.get(c.node());
            for (int i = 0; i < n.counts[l]; i++) {
                int x = n.links[l][i];
                if (visited.get(x)) {
                    continue;
                }
                visited.set(x);
                visitedCount[0]++;
                Node xn = nodes.get(x);
                float d = dist(q, qc, xn);
                if (results.size() < ef || d < results.peek().d()) {
                    candidates.add(new Cand(x, d));
                    if (accept == null || accept.test(xn)) {
                        results.add(new Cand(x, d));
                        if (results.size() > ef) {
                            results.poll();
                        }
                    }
                }
            }
        }
        exhausted[0] = !stopped;
        List<Cand> out = new ArrayList<>(results);
        out.sort((a, b) -> Float.compare(a.d(), b.d()));
        return out;
    }

    /** The distance that steers the graph, from {@code q} (with its coefficient) to node {@code n}. */
    private float dist(float[] q, float qc, Node n) {
        return switch (metric) {
            case COSINE, L2_UNIT -> Kernels.squaredL2Scaled(q, qc, n.nav, n.coef);
            case L2, DOT -> Kernels.squaredL2(q, n.nav);
        };
    }

    // ---- rebuilding ----

    /**
     * The same graph rebuilt with {@code entropy}: every node that may still be read, one alive or ended after
     * {@code horizon}, inserted again in the order it came, with its lifetime; for {@code dot}, with every
     * augmentation under the largest norm among them.
     */
    @Override
    public HnswGraph rebuilt(Timestamp horizon, Entropy entropy) {
        HnswGraph g = new HnswGraph(metric, dims, m, efConstruction, entropy);
        for (Node n : nodes) {
            if (n.until == null || n.until.compareTo(horizon) > 0) {
                g.maxNorm = Math.max(g.maxNorm, n.norm);
            }
        }
        g.normAtBuild = g.maxNorm;
        for (Node n : nodes) {
            if (n.until == null || n.until.compareTo(horizon) > 0) {
                g.insert(n.id, n.raw, n.from, n.until);
            }
        }
        return g;
    }

    /**
     * For {@code dot}, before a bulk load: the largest norm the vectors about to be inserted have, so every one is
     * augmented against it, and growth is measured from it. Without it, early nodes are augmented against a smaller N
     * and recall suffers (measured: 0.41 against 0.999 at 20,000 clustered vectors).
     */
    public void reserveNorm(float norm) {
        maxNorm = Math.max(maxNorm, norm);
        normAtBuild = maxNorm;
    }

    /** A vector's norm, as {@link #reserveNorm} takes it. */
    public static float norm(Vec v) {
        return (float) Math.sqrt(Kernels.squaredNorm(v.widened()));
    }

    // ---- its file (slice 4 plan §7.5) ----

    /** The format {@link #save} writes. */
    static final int FORMAT = 2;

    /**
     * Writes the graph, format {@value #FORMAT}: the format; the metric, dimensions, m and efConstruction; the
     * largest norm and the norm at build; the entry point; the node count; then each node in insertion order: entity
     * ID, from, until (if any), level, elements as float bits, for {@code dot} its augmentation, and its links per
     * layer. In {@code cosine} and {@code l2_unit}, a zero vector is a node of level 0 with no links, which no node
     * links to (format 1 left them out, so a file of it is rebuilt). The coefficient and norm are computed again on
     * load, by the same kernel, so they are the same bits.
     * Checksums and blocks are the caller's.
     */
    @Override
    public boolean save(java.io.DataOutput out) throws java.io.IOException {
        out.writeInt(FORMAT);
        out.writeUTF(metric.text());
        out.writeInt(dims);
        out.writeInt(m);
        out.writeInt(efConstruction);
        out.writeFloat(maxNorm);
        out.writeFloat(normAtBuild);
        out.writeInt(entry);
        out.writeInt(nodes.size());
        for (Node n : nodes) {
            out.writeLong(n.id.high());
            out.writeLong(n.id.low());
            writeTs(out, n.from);
            out.writeBoolean(n.until != null);
            if (n.until != null) {
                writeTs(out, n.until);
            }
            out.writeByte(n.level());
            for (float f : n.raw) {
                out.writeFloat(f);
            }
            if (metric == ScoreMode.DOT) {
                out.writeFloat(n.nav[dims]);
            }
            for (int l = 0; l <= n.level(); l++) {
                out.writeInt(n.counts[l]);
                for (int i = 0; i < n.counts[l]; i++) {
                    out.writeInt(n.links[l][i]);
                }
            }
        }
        return true;
    }

    /**
     * A graph read back from what {@link #save} wrote, for an index declared with these parameters; its levels from
     * now on drawn from {@code entropy}.
     *
     * @throws java.io.IOException if the bytes are damaged, of another format, or of another declaration
     */
    public static HnswGraph read(ScoreMode metric, int dims, int m, int efConstruction, Entropy entropy,
                                 java.io.DataInput in) throws java.io.IOException {
        int format = in.readInt();
        if (format != FORMAT) {
            throw new java.io.IOException("HNSW file format " + format + "; this build reads " + FORMAT);
        }
        String savedMetric = in.readUTF();
        int savedDims = in.readInt();
        int savedM = in.readInt();
        int savedEf = in.readInt();
        if (!savedMetric.equals(metric.text()) || savedDims != dims || savedM != m || savedEf != efConstruction) {
            throw new java.io.IOException("an HNSW file of " + savedMetric + ", " + savedDims + " dimensions, m "
                    + savedM + ", efConstruction " + savedEf + ", for an index declared otherwise");
        }
        HnswGraph g = new HnswGraph(metric, dims, m, efConstruction, entropy);
        g.maxNorm = in.readFloat();
        g.normAtBuild = in.readFloat();
        int entry = in.readInt();
        int count = in.readInt();
        if (count < 0 || entry < -1 || entry >= count || (count == 0 && entry >= 0)) {
            throw new java.io.IOException("an HNSW file of " + count + " nodes with entry " + entry);
        }
        BitSet zero = new BitSet(count);
        for (int idx = 0; idx < count; idx++) {
            Id id = new Id(in.readLong(), in.readLong());
            Timestamp from = readTs(in);
            Timestamp until = in.readBoolean() ? readTs(in) : null;
            int level = in.readByte();
            if (level < 0 || level > MAX_LEVEL) {
                throw new java.io.IOException("node " + idx + " at level " + level);
            }
            float[] raw = new float[dims];
            for (int i = 0; i < dims; i++) {
                raw[i] = in.readFloat();
            }
            float norm = (float) Math.sqrt(Kernels.squaredNorm(raw));
            float coef = norm == 0 ? 0 : 1f / norm;
            float[] nav = raw;
            if (metric == ScoreMode.DOT) {
                nav = java.util.Arrays.copyOf(raw, dims + 1);
                nav[dims] = in.readFloat();
            }
            Node n = new Node(id, raw, nav, coef, norm, from, level, m, g.m0);
            n.until = until;
            for (int l = 0; l <= level; l++) {
                int c = in.readInt();
                if (c < 0 || c > (l == 0 ? g.m0 : m)) {
                    throw new java.io.IOException("node " + idx + " has " + c + " links at layer " + l);
                }
                for (int i = 0; i < c; i++) {
                    int x = in.readInt();
                    if (x < 0 || x >= count || x == idx) {
                        throw new java.io.IOException("node " + idx + " links to " + x + " of " + count);
                    }
                    n.links[l][i] = x;
                }
                n.counts[l] = c;
            }
            g.nodes.add(n);
            if (coef == 0 && (metric == ScoreMode.COSINE || metric == ScoreMode.L2_UNIT)) {
                if (level != 0 || n.counts[0] != 0 || idx == entry) {
                    throw new java.io.IOException("zero vector " + idx + " placed in a " + metric.text() + " graph");
                }
                g.unplaced.add(idx);
                zero.set(idx);
            }
            if (until == null) {
                if (g.live.put(id, idx) != null) {
                    throw new java.io.IOException("entity " + id + " has two live nodes");
                }
            } else {
                g.dead++;
            }
        }
        for (Node n : g.nodes) {                            // a link to a node is at a layer that node has
            for (int l = 0; l <= n.level(); l++) {
                for (int i = 0; i < n.counts[l]; i++) {
                    if (g.nodes.get(n.links[l][i]).level() < l) {
                        throw new java.io.IOException("a link at layer " + l + " to a node below it");
                    }
                    if (zero.get(n.links[l][i])) {
                        throw new java.io.IOException("a link to zero vector " + n.links[l][i]);
                    }
                }
            }
        }
        if ((entry >= 0) != (g.unplaced.size() < count)) {
            throw new java.io.IOException("an HNSW file of " + count + " nodes, " + g.unplaced.size()
                    + " of them zero vectors, with entry " + entry);
        }
        g.entry = entry;
        return g;
    }

    private static void writeTs(java.io.DataOutput out, Timestamp t) throws java.io.IOException {
        out.writeLong(t.wallMicros());
        out.writeInt(t.logical());
    }

    private static Timestamp readTs(java.io.DataInput in) throws java.io.IOException {
        long wall = in.readLong();
        int logical = in.readInt();
        try {
            return new Timestamp(wall, logical);
        } catch (IllegalArgumentException e) {
            throw new java.io.IOException("a timestamp " + wall + "." + logical);
        }
    }

    /** Each entity's elements in the version visible at {@code at}. For tests. */
    public Map<Id, float[]> visible(Timestamp at) {
        Map<Id, float[]> out = new HashMap<>();
        for (Node n : nodes) {
            if (n.visibleAt(at) && out.put(n.id, n.raw.clone()) != null) {
                throw new IllegalStateException("two versions of " + n.id + " visible at " + at);
            }
        }
        return out;
    }

    /** Whether {@code other} is the same graph, node for node and link for link. For tests. */
    public boolean sameAs(HnswGraph other) {
        if (other.nodes.size() != nodes.size() || other.entry != entry || other.dead != dead
                || Float.compare(other.maxNorm, maxNorm) != 0 || Float.compare(other.normAtBuild, normAtBuild) != 0) {
            return false;
        }
        for (int i = 0; i < nodes.size(); i++) {
            Node a = nodes.get(i);
            Node b = other.nodes.get(i);
            if (!a.id.equals(b.id) || !a.from.equals(b.from) || !java.util.Objects.equals(a.until, b.until)
                    || a.level() != b.level() || !java.util.Arrays.equals(a.nav, b.nav)
                    || Float.compare(a.coef, b.coef) != 0) {
                return false;
            }
            for (int l = 0; l <= a.level(); l++) {
                if (!java.util.Arrays.equals(a.links[l], 0, a.counts[l], b.links[l], 0, b.counts[l])) {
                    return false;
                }
            }
        }
        return true;
    }
}
