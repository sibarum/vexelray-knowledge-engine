# Idea: dual-lattice quantization (rationals and φ)

Status: **idea, not a slice.** Recorded 2026-12-01 from a design conversation. Experiments 1 and 2 ran the same day
(§4, results): they reject the two-lattice pair and point to three conjugate hexagonal partitions instead, a
low-dimensional index only. Experiment 3 (the E₈ codec, on GloVe) passed its kill criterion.
**Parked 2026-12-03 by the author: vector search uses HNSW (slice 4) for now.** Revisit the E₈ codec when the engine
needs vector compression or fast filtered scans; first checks then: modern transformer embeddings, the published
extended RaBitQ, SIMD scan speed, and filtered scans against HNSW by selectivity. Nothing here is decided; whether any of
it becomes a slice is the author's call, after the experiments in §4. It would sit behind the vector index plugin
interface (architecture.md §10) beside flat and HNSW, and would need no protocol change.

---

## 1. The idea in one sentence

Quantize every value in two partitions at once, one built on **rationals** (a Stern–Brocot / mediant tree) and one
built on **φ** (a lattice with coordinates in ℤ[φ]), and use Galois conjugation to prove that every stored point lies
well inside a cell of at least one of them, so the pair has no shared blind spot on the data that is actually stored.

Walking both trees at once gives a neighbourhood graph; the cell addresses double as the stored, quantized value.

## 2. Why it should work

**Opposite ends of Diophantine approximation.** Real data piles up on simple rationals (rounded values, counts,
grid-snapped coordinates); a mediant tree's seams are exactly those rationals. φ = [1; 1, 1, …] is the worst
approximable number (Hurwitz: the constant √5 in |x − p/q| < 1/(√5 q²) is sharp because of φ), so a φ-lattice's seams
stay as far as possible from simple rationals. Each partition's failure set is where the other is strongest.

**The limit it does not beat.** To keep every pair within r in one cell of at least one of k partitions of ℝᵈ needs
k ≥ d + 1 (Lebesgue covering dimension), whatever the partitions. Two partitions cannot cover *all* of ℝᵈ. The claim
here is narrower: quantized data is a discrete set of rationals, and for that set a deterministic bound is possible.

**The conjugate supplies the bound (1D, sketched).** For a seam at β ∈ ℚ(√5) \ ℚ and a point p/q, qβ − p is a nonzero
element of ℤ[φ] up to a fixed denominator, so its norm (qβ − p)(qβ′ − p) is a nonzero rational of bounded
denominator. The conjugate factor is O(q), hence |β − p/q| ≥ c/q², with c computable from the lattice. The
d-dimensional version (seams are hyperplanes with ℤ[φ] normals) should follow from the same norm argument; unchecked.

**Higher dimensions.** The 2D pair is Gaussian (square) and Eisenstein (hexagonal); overlaid they are quasiperiodic
(12-fold). In 4D the icosians (quaternions over ℤ[φ], 120 units, H₄) carry φ; with the right norm form they are the E₈
lattice (Conway & Sloane, ch. 8), whose 240 minimal vectors are the integral octonion units. So E₈ is a candidate
8-dim codec (768 = 96 × 8), and the Galois conjugation φ ↦ −1/φ gives its canonical conjugate pair of views.

## 3. The convergence-rate signal

Walking a value down both trees, each step narrows its cell. The two sides narrow differently:

- **Rational side:** adaptive. The run lengths of the path are the continued-fraction terms a₁, a₂, …; a long run
  means the value sits very close to a simple rational, which is a seam of this tree. A generic real gains about
  3.42 bits per term (Lévy's constant); structured data gains far more on some terms.
- **φ side:** if the lattice refines by a fixed factor per level, it narrows at a constant rate for every value. It
  is a uniform ruler.

So the rational side's rate measured against the φ side's clock is a per-value, per-scale estimate of how much
rational structure the value has. Candidate uses, most practical first:

1. **Routing.** A long run on the rational side says "this point is near a rational seam, its neighbours may be
   across it": search the φ side's neighbourhood for it. The rate *is* the blind-spot detector, per point, for free.
2. **Codec choice.** The two code lengths are two descriptions of the same value; keep the shorter (minimum
   description length). It would detect upstream rounding (a column rounded to 0.01, float32 artefacts) without
   being told.
3. **Column statistics.** The distribution of terms over a column against the Gauss–Kuzmin / Lévy baselines says
   whether the data is measured, rounded or synthetic. Speculative; useful for provenance or anomaly checks at best.

## 4. Experiments, each with a kill criterion

1. **2D, an afternoon.** Rounded real-world 2D data (geo coordinates). Count true neighbour pairs (within r) split by
   both partitions for: square + shifted square, square + hexagonal, mediant tree + hexagonal. *Kill:* the φ-side
   pairs do not clearly beat square + shifted square.
2. **Routing signal, with experiment 1.** Does a long rational run predict that the rational tree splits a true
   neighbour pair? *Kill:* no better than chance.
3. **E₈ codec, a day or two.** A public embedding set (~1M vectors): recall@10 against bytes per vector for E₈, `int8`,
   PQ and RaBitQ, and check that E₈ results are bit-identical across runs and thread counts. *Kill:* E₈ well short of
   RaBitQ at equal bytes; then keep the determinism goal with a simpler exact integer codec.

### Results of experiments 1 and 2 (2026-12-01)

Run on synthetic data, not real geo data: 200,000 points per set, one seed, r ∈ {0.001, 0.003}, cell size s ∈ {5, 10,
20} × r, equal cell areas. Code, method and full output: [experiments/dual-lattice-2d](../experiments/dual-lattice-2d/).

**Two different lattices lose to one lattice shifted (experiment 1's kill criterion is met for that variant).** On
continuous data at s = 5r, pairs missed by both partitions:

| SQ + SQ shifted ½ | SQ + SQ shifted φ−1 | SQ + HEX | FAREY + HEX | HEX + HEX rotated 30° | HEX + HEX shifted to a deep hole |
|---|---|---|---|---|---|
| 1.24% | 1.27% | 2.79% | 2.73% | 2.69% | 1.74% |

A hexagon alone splits about 5% fewer pairs than a square (its perimeter is shorter), but two partitions with
unrelated seams behave as independent (0.163 × 0.155 ≈ 2.5%). Parallel seams offset by about half a cell are
anti-correlated, which halves the joint miss. The mediant tree (FAREY) splits more pairs than a square grid on its
own: its uneven cells add seams.

**The φ offset helps only at some scales.** It ties the ½ offset on continuous data and on 1/1000 rounding. On mixed
rounding it misses 48× fewer pairs at r = 0.001, s = 20r (0.035% against 1.70%), where the ½ offset lands on the 1/100
grid, and 2× more at r = 0.003, s = 5r (2.05% against 0.96%), where half of the φ seams pass within 0.00073 of a 1/100
value: the c/q² margin of §2 is smaller than r there. So the surviving claim is narrow: choose each level's offset to
keep seams far from the data's rounding grid; φ is a good default, not a guarantee.

**Routing works (experiment 2 passes).** Searching only the partition the query sits deepest in misses about 1% at
s = 10r, against about 8.3% for one fixed partition. Routing used the exact distance to the nearest seam; whether a
long continued-fraction run is a good proxy for it is not tested.

**Three conjugate hexagonal partitions are the best result.** The lattice and its shifts to the two deep holes, by
1/(1 − ω) and by its complex conjugate 1/(1 − ω̄) (the three cosets of the lattice in its index-3 superlattice), are
d + 1 = 3 partitions, the Lebesgue minimum in 2D. Neither they nor three square grids shifted by 0, ⅓ and ⅔ of a cell
ever split a pair in all three. The difference is in routed search, where one search is enough:

| Routed miss at s = 5r, r = 0.001 | continuous | rounded 1/1000 | mixed rounding |
|---|---|---|---|
| SQ, shifted 0, ⅓, ⅔ | 0.21% | 3.98% | 0.89% |
| HEX, lattice and both deep holes | **0.005%** | **0.11%** | **0.04%** |

Both triples have a worst-case margin (`Delta.java`): every point lies at least δ inside a cell of one of the three,
δ = s/6 for the squares and δ ≈ 0.179 s (a/6, with a the hexagonal spacing) for the hexagons. So when s ≥ 6r (squares)
or s ≥ 5.6r (hexagons), routed search provably misses nothing, which matches the zero misses measured at s = 10r and
20r. The hexagons' worst case is only 7% better; their advantage is that far fewer points come near it.

Rotating the hexagonal lattice by 30° is the worst way to pair it: no seam direction is shared, so the two
partitions are independent.

**What changes.** A conjugate *pair* of different lattices is out. The candidate is now a conjugate *triple* of one
lattice, the hexagonal lattice and its two deep-hole shifts, searched by routing, with the margin δ as a lemma for
[proofs/](../../proofs/README.md) (it is elementary). Its higher-dimensional analogue is the open question: the d + 1
cosets of a lattice in a superlattice, such as A_d in A_d*. Not yet tested: real data, other seeds, more than 2D.

### Results of the dimension-scaling experiment (2026-12-01)

The d + 1 cosets of A_d in A_d* (shifts by its glue vectors; in 2D, exactly the hexagonal triple above) against
d + 1 square grids with Chan's shifts k/(d+1), for d = 2, 3, 4, 6, 8. Pairs are sampled, not enumerated. Code, method
and output: [experiments/dual-lattice-nd](../experiments/dual-lattice-nd/).

| d | δ squares (= 1/(2(d+1))) | δ A_d (estimate) | routed miss at s = 5r, squares | routed miss at s = 5r, A_d | ratio |
|---|---|---|---|---|---|
| 2 | 0.167 s | 0.179 s | 0.23% | 0.006% | 38× |
| 3 | 0.125 s | 0.140 s | 0.97% | 0.049% | 20× |
| 4 | 0.100 s | 0.116 s | 1.61% | 0.110% | 15× |
| 6 | 0.071 s | 0.086 s | 2.65% | 0.250% | 11× |
| 8 | 0.056 s | 0.069 s | 3.59% | 0.417% | 9× |

(Uniform continuous data; the clustered and rounded sets agree within a factor of about 1.5.) No pair was ever split
by all d + 1 partitions of either family, and both families reach zero routed misses once s ≥ r/δ, as the margin
predicts.

- **The coset family keeps its lead in every dimension tested**, and its margin advantage grows (7% at d = 2, 23% at
  d = 8). But the routed-miss advantage narrows from 38× to 9×. The kill criterion of the plan is met by the letter
  (A_d's miss rate grows faster), not in substance (it stays lower).
- **δ shrinks like 1/d in both families**, as predicted (δ·(d+1) is 0.54 to 0.62 for A_d, exactly ½ for squares).
- **The decisive number is cost, not misses.** A guaranteed single-cell search needs cells of side r/δ, and the cell
  holds (r/δ)^d / V_d(1) times the r-ball's volume, so that many times more points than true neighbours:

  | d | 2 | 3 | 4 | 6 | 8 |
  |---|---|---|---|---|---|
  | cell side, A_d | 5.6r | 7.1r | 8.6r | 11.6r | 14.6r |
  | cell volume / ball volume, A_d | 10 | 86 | 1,100 | 480,000 | 5 × 10⁸ |
  | the same, squares | 12 | 120 | 2,000 | 1.5 × 10⁶ | 2.7 × 10⁹ |

**Verdict: a low-dimensional index.** For d ≤ 3 it is excellent (a cell 10 to 90 times the ball, with a provable
no-miss guarantee and 20 to 40× fewer routed misses than shifted grids); d = 4 is workable; by d = 6 the guarantee
costs scanning hundreds of thousands of times more points than it returns. Embeddings would have to be projected to
3 or 4 dimensions first, which discards most of what they encode. So this direction serves geo, geo × time and small
feature spaces, not embedding search; the E₈ codec (experiment 3) stays the separate track for vectors.

### Experiment 3, synthetic data: the E₈ codec (2026-12-01)

Synthetic data only so far: 100,000 vectors in 128 dimensions, i.i.d. Gaussian and a Gaussian mixture with a decaying
spectrum, both after a randomized Hadamard rotation. Code, method and output:
[experiments/e8-codec](../experiments/e8-codec/).

| bits/dim | SQ SNR | E₈ SNR | PQ SNR | bound | recall@10 SQ / E₈ / PQ (mixture) | encode µs, SQ / E₈ / PQ |
|---|---|---|---|---|---|---|
| 1 | 4.44 dB | 4.99 dB | 5.63 dB | 6.02 dB | 0.557 / 0.558 / 0.555 | 0.2 / 8 / 14 |
| 2 | 9.32 dB | 10.20 dB | 10.48 dB | 12.04 dB | 0.717 / 0.728 / 0.728 | 0.2 / 5 / 19 |
| 4 | 19.53 dB | 21.30 dB | 21.21 dB | 24.08 dB | 0.901 / 0.911 / 0.907 | 0.2 / 1.8 / 31 |

(Mixture dataset; the Gaussian one gives the same SNR ordering, except that E₈ beats PQ at 2 bits, 10.19 against
10.08 dB.)

- **With no training, E₈ matches trained PQ from 2 bits/dim up** and beats scalar quantization by 0.9 dB (2 bits)
  to 1.8 dB (4 bits). E₈'s codebook is fixed, so it never goes stale as data changes and every replica encodes alike;
  PQ needs k-means and retraining.
- **At 1 bit/dim trained PQ wins on clustered data** (5.63 against 4.99 dB): 256 fitted centroids beat 241 fixed ones
  when the data has structure.
- **SNR gains move recall only a little**: 1 to 4 points of recall@10 over scalar quantization. Fewer bits or a
  reranking step may matter more than the codec itself.
- **E₈ is cheap at high rates**: 1.8 µs per 128-dim vector at 4 bits, unoptimized, against 31 µs for PQ. Scalar
  quantization is faster still.
- **Headroom:** the overload fallback loses 0.17 dB at 2 bits against an exact codebook search.

### Experiment 3 on real embeddings: GloVe 6B (2026-12-01)

GloVe 100d and 300d, 399,000 base vectors and 1,000 held-out queries each, unit-normalized (angular). RaBitQ added
(an extended-RaBitQ approximation for 2 and 4 bits; 1-bit RaBitQ is the sign code), and every codec also read with
RaBitQ's corrected distance estimator (recall\*). Output: [results-glove.txt](../experiments/e8-codec/results-glove.txt).

Best recall@10 of each codec, plain or corrected, whichever is higher:

| bits/dim (bytes/vec at 300d) | SQ | RaBitQ | PQ (trained) | E₈ |
|---|---|---|---|---|
| 100d, 1 | 0.336 | 0.326 | 0.365 | **0.367** |
| 100d, 2 | 0.605 | 0.607 | **0.646** | **0.646** |
| 100d, 4 | 0.868 | 0.881 | 0.892 | **0.894** |
| 300d, 1 (38 B) | 0.457 | 0.456 | 0.479 | **0.488** |
| 300d, 2 (76 B) | 0.701 | 0.702 | 0.723 | **0.724** |
| 300d, 4 (152 B) | 0.899 | 0.902 | 0.915 | **0.919** |

SNR on GloVe is within 0.1 dB of the synthetic run for every codec: after the rotation, real embeddings look
Gaussian to a quantizer, so the synthetic numbers carry over.

- **The kill criterion is not met.** E₈ beats RaBitQ at every rate tested, by 2 to 4 points of recall at 1 and 2
  bits and 1.3 to 1.7 points at 4 bits, and ties or edges out trained PQ everywhere, with no training. (The RaBitQ
  here is an approximation: 64 candidate steps, not the exact search of the published method.)
- **RaBitQ's corrected estimator is worth more than the codec choice at low rates**, and it applies to any codec:
  E₈ at 2 bits on 300d goes from 0.680 to 0.724 with it. A real codec would use E₈ codes with the corrected estimator.
- **Deterministic:** every codec re-encodes bit-identically, sequentially or in parallel, and on 3 or 20 threads.
- **Speed:** E₈ at 4 bits encodes a 300-dim vector in 4.3 µs against PQ's 46 µs, unoptimized; scalar codes are ten
  times faster again. Search-side cost (distance from a query to an E₈ code via lookup tables) is untested.
- **The size of the win is modest:** about one point of recall over the best alternative at 2–4 bits. What E₈ buys
  is PQ-level quality with no training, a fixed codebook that never goes stale, and bit-exact encodes on every
  replica.

### Experiment 3, search side: scoring cost and scan-then-rerank (2026-12-01)

Same GloVe split; code and output: [E8Search.java](../experiments/e8-codec/E8Search.java),
[results-search.txt](../experiments/e8-codec/results-search.txt). GloVe 300d, single thread, plain Java:

| Code | bits/dim | SNR | full-scan recall@10 | ns per vector scored |
|---|---|---|---|---|
| float32 | 32 | exact | 1 | 156 |
| int8 scalar | 8 | | | 136 |
| PQ8 (lookup table) | 1 | 4.91 dB | 0.479 | 14 |
| **E8-241 (lookup table)** | 0.99 | 4.96 dB | 0.488 | 14 |
| PQ4 (lookup table) | 2 | 10.04 dB | 0.723 | 30 |
| E8-56881 (table decode) | 1.97 | 10.13 dB | 0.724 | 107 |
| **E8-241 + residual E8-241** (two lookups) | 1.98 | 9.87 dB | 0.714 | 21 |

Recall@10 when a scan keeps the best R and reranks them with the float vectors:

| Scan | R = 20 | 50 | 100 | 200 | 500 |
|---|---|---|---|---|---|
| E8-241 (1 bit) | 0.644 | 0.804 | 0.889 | 0.947 | 0.984 |
| E8-241 + residual (2 bits) | 0.898 | 0.981 | **0.997** | 1.000 | 1.000 |

(Reranking with a 2-bit E8 code of the residual instead of floats saturates at the 4-bit full-scan recall, 0.901, by
R = 100; a residual tier is worth less than one 4-bit E8 code, 19.46 against 21.14 dB.)

- **Decoding the 56881-point codebook through a table is too slow to scan with**: 3.5× PQ4's cost for the same bits.
  The structured codebook that E₈ allows has to be paid for at scan time, unless it is decoded with arithmetic or an
  E8P-style factored table.
- **Two 1-bit E₈ codes, base plus residual, are the practical 2-bit code**: 0.26 dB below the lattice code, about PQ4's
  recall, scored at PQ speed or better from one 241-entry table per block, and still with no training.
- **The layout that works: a 2-bit E8-241x2 scan, then a float rerank of the top 100: recall@10 0.997** on GloVe 300d
  (0.986 on 100d), scanning 76 bytes per vector. In the engine the float vector is already in the row, so the rerank
  is 100 row reads.
- **Caveat on speed:** these are scalar Java loops. Native PQ "fast scan" packs 4-bit codes so that a 16-entry table
  fits in a SIMD register; a 241-entry table cannot use that trick and would need gathers. Whether E₈ stays level with
  PQ under SIMD is untested.

## 5. What to prove in [proofs/](../../proofs/README.md), if it goes ahead

None of this is required: the repo requires proofs only for protocol changes, and a vector index is not one (slice 4
treats the flat evaluator as the specification). These are proved because the index makes guarantees that tests can
only sample. Definitions are computable, as in `Model.lean`, so they double as oracles for the Java tests.

**Tier 1: the contract, before any Java.**

1. **The codec is correct.** The Stern–Brocot encoder and decoder are computable functions; decoding a truncated path
   gives a convergent or semiconvergent of the input; the error is at most 1/(q_k q_{k+1}); and code order matches
   numeric order, which bucket prefixes and range scans depend on. Mathlib's continued fractions and their
   convergent error bounds should carry most of it.
2. **The tree's shape depends only on its contents.** With fixed split points and "split when count > B", the tree is
   a function of the set of points, not of insertion order (the analogue of `prepare_perm` / `step_perm` in
   `Batch.lean`), so every replica builds the same tree. Deleting a point undoes inserting it.
3. **Pruning never drops a true neighbour.** The lower bound on the distance from a query to anything in a cell never
   exceeds the true distance, so exact branch-and-bound search returns exactly flat's top-k, ties broken by entity
   ID.
4. **Visibility.** What the index returns, filtered at snapshot S, equals flat at S.

**Tier 2: the new claims, before relying on them.** Only after experiment 1 (§4) succeeds.

5. **The conjugate-norm bound in 1D:** for β ∈ ℚ(√5) \ ℚ there is an explicit c > 0 with |β − p/q| ≥ c/q² for every
   p/q (the norm from Mathlib's `Zsqrtd`). Proved before anything says "no blind spots".
6. **The d-dimensional version**, for hyperplane boundaries with ℤ[φ] normals. Unchecked; the likeliest to fail or
   need extra conditions.
7. **Coverage:** stored points of denominator ≤ Q closer than r(Q) share a cell of at least one partition.

**Tier 3: measured, not proved.** Recall, and E₈ against RaBitQ, are empirical. The routing signal and the
Lévy / Gauss–Kuzmin rates are ergodic theory, mostly absent from Mathlib: a large project for a heuristic. The E₈
decoder's correctness (it returns a nearest lattice point) is provable and finite, worth it only if experiment 3
adopts E₈.

**Order:** tier 1 alongside the first slice plan; the 2D experiment before tier 2.

## 6. The point of it

Almost every vector store scores with floats whose results move with hardware, SIMD width and thread count. This
engine already fixes one reduction order and proves its protocols. Exact integer lattice codes would add bit-identical
nearest-neighbour answers on every replica, an error bound that is stated and proved, and vector reads consistent
under MVCC. That combination, not any single quantizer, is the part that looks new. Novelty is unchecked against the
literature.

## References

- T. M. Chan, *Approximate nearest neighbor queries revisited*, 1998 (shifted quadtrees, d + 1 shifts).
- J. H. Conway, N. J. A. Sloane, *Sphere Packings, Lattices and Groups*, ch. 8 (icosians, E₈) and ch. 20 (fast
  lattice decoders).
- M. Viazovska, *The sphere packing problem in dimension 8*, 2016.
- A. Tseng et al., *QuIP#*, 2024 (E₈ codebooks for LLM weights).
- J. Gao, C. Long, *RaBitQ*, 2024 (the baseline to beat).
