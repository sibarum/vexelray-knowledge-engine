# Dual-lattice experiment 1 (2D)

Experiment 1 and 2 of [idea-dual-lattice.md](../../plans/idea-dual-lattice.md) §4. Not part of the Maven build. Run with
a JDK 25 from this directory:

```
java -Xmx8g Experiment.java > results.txt
java Delta.java
```

`Experiment.java` makes four synthetic datasets of 200,000 points in [0,1)² (uniform; clustered; clustered rounded to
1/1000; clustered with mixed rounding 1/100, 1/1000, 1/10⁴), with fixed seeds. It finds every pair at distance
0 < d ≤ r exactly (integer coordinates over 10⁹), and for each combination of partitions with equal cell area s²
reports the share of pairs split by **all** of them, and the share missed when each query searches only the partition
it sits deepest in (**routed**). `Delta.java` computes, for the two three-partition sets, the worst case over all
points of the best distance to a seam: below it, routed search misses nothing.

[results.txt](results.txt) is the output of the run recorded in the idea note.
