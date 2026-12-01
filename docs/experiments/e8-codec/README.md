# E8 codec experiment (experiment 3)

Experiment 3 of [idea-dual-lattice.md](../../plans/idea-dual-lattice.md) §4. Not part of the Maven build. Run with a
JDK 25 from this directory:

```
java -Xmx8g E8Bench.java > results.txt                                       # synthetic, under a minute
java -Xmx14g E8Bench.java glove path/to/glove.6B.zip 100 300 > results-glove.txt   # about 7 minutes on 20 cores
java -Xmx8g E8Bench.java base.fvecs queries.fvecs ...                        # other data, pairs of .fvecs files
```

GloVe is `glove.6B.zip` (862 MB) from <https://downloads.cs.stanford.edu/nlp/data/glove.6B.zip>, read in place; it is
not checked in. Its 400,000 word vectors are normalized to unit length (angular distance), shuffled with a fixed seed,
and split into 1,000 queries and 399,000 base vectors.

Every codec gets the same input: vectors centred on the dataset mean, padded to a multiple of 8, rotated (three rounds
of random signs and Walsh–Hadamard for a power-of-two dimension, a dense random orthogonal matrix otherwise), and
divided by their own RMS. The RMS is one float per vector, the same for every codec, and is not counted in bits/dim.
After the rotation each coordinate is close to N(0, 1).

| Codec | What it is | Training |
|---|---|---|
| SQb | uniform scalar quantizer, b bits per coordinate, step tuned for least MSE | none |
| PQm | product quantizer, m-dim subvectors, 256 k-means centroids each (8 bits per m dims) | k-means on 20,000 vectors |
| E8-N | each 8-dim block snapped to the E8 lattice (Conway–Sloane decoder), scale tuned; the codebook is the N lattice points of norm² ≤ L | none |
| RQb | extended-RaBitQ style: a b-bit grid whose step is chosen per vector to maximize the cosine with the vector | none |

E8-241 (L = 2: the origin and the 240 roots, 0.99 bits/dim) searches its codebook exhaustively. E8-56881 (L = 10,
1.97 bits/dim) and E8-4.2e9 (L = 180, 3.99 bits/dim) decode the lattice directly; a point that decodes outside the
codebook ("overload") is shrunk towards the origin until it decodes inside. That fallback is crude: an exact search
of the 56881-point codebook gives 4% less MSE (0.17 dB), measured on the tuning sample and printed in the output.

RQb is an approximation of extended RaBitQ (64 candidate steps rather than its exact search). 1-bit RaBitQ itself is
SQ1 read with the corrected estimator (the sign code), so it has no row of its own.

Columns:

- **SNR**: signal energy over reconstruction error, in the rotated, centred space. **bound** is 6.02 dB per bit, the
  rate–distortion limit for i.i.d. Gaussian data, which the rotation approximately produces.
- **recall@10**: the share of each query's exact 10 nearest neighbours found among the 10 nearest reconstructions
  (full scan, query unquantized).
- **recall\***: the same with RaBitQ's corrected estimator, applied to every codec: store |o| and ⟨r̂, ô⟩ per vector
  (two floats instead of the RMS) and estimate ⟨q, o⟩ ≈ |o| ⟨q, r̂⟩ / ⟨r̂, ô⟩.
- **us/vec**: single-threaded encode time per vector. None of the codecs is optimized.
- **hash**, **seq=**: a hash of all reconstructions from the parallel encode, and whether a sequential re-encode of
  the first 20,000 vectors is bit-identical. Rerunning with `-Djava.util.concurrent.ForkJoinPool.common.parallelism=3`
  gives the same hashes as the 20-thread run.

The program first checks the lattice: the enumerated codebooks have the sizes the theta series of E8 predicts
(1 + 240 Σ σ₃(m)), and the decoder agrees with brute force on 200,000 random points.

[results.txt](results.txt) (synthetic) and [results-glove.txt](results-glove.txt) are the outputs of the runs recorded
in the idea note.
