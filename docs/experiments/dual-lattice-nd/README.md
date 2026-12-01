# Dual-lattice experiment: dimension scaling

Follows [dual-lattice-2d](../dual-lattice-2d/README.md); results are recorded in
[idea-dual-lattice.md](../../plans/idea-dual-lattice.md) §4. Not part of the Maven build. Run with a JDK 25 from
this directory (about 30 seconds on 20 cores):

```
java -Xmx12g ExperimentD.java > results.txt
java -Xmx12g ExperimentD.java 2 3     # chosen dimensions only
```

For d = 2, 3, 4, 6, 8 it compares two families of d + 1 partitions with cell volume s^d:

- **SQ:** square grids shifted by k/(d+1) of a cell along the diagonal, k = 0..d (Chan's shifts).
- **A:** the lattice A_d shifted by its glue vectors [k], k = 0..d: the d + 1 cosets of A_d in A_d*. In 2D these are
  the hexagonal lattice and its two conjugate deep-hole shifts.

Within-r pairs cannot be enumerated in high dimensions (3^d cell lookups, and almost no point has a neighbour within
r), so pairs are **sampled**: a dataset point as the query, and a neighbour at 0 < dist ≤ r = 0.003, either the query
plus a uniform offset in the ball (continuous data) or a uniformly chosen rounding-grid point within r (rounded
data). d = 2 reproduces the exact 2D run for continuous data and 1/1000 rounding; for **mixed rounding the sampler
is approximate** (it gives about half the exact square-grid miss rate at d = 2).

Each line reports the share of pairs split by partition k = 0 alone, by all d + 1, and by the one partition the query
sits deepest in (routed). The header of each dimension gives the worst-case margin δ (in units of s), estimated by
sampling with local refinement, so an upper bound; for SQ it matches the exact value 1/(2(d+1)).
