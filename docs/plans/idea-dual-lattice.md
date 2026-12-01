# Idea: dual-lattice quantization (rationals and φ)

Status: **idea, not a slice.** Recorded 2026-12-01 from a design conversation. Nothing here is decided; whether any of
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
