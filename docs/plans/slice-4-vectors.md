# Slice 4: vectors

Status: **done** (2026-12-04): V0 to V4 done 2026-12-01, V5 and V6 done 2026-12-04. Planned 2026-11-30. This is the fourth slice of [architecture.md](../architecture.md), after
[slice 3](slice-3-graph.md): what is built, the decisions taken for it, the order to build it in, and how each step is
shown to be done.

Slices 2 and 3 left entities, references and edge entities, queried through a plan IR with joins and traversals.
This slice gives every entity a **vector set** (architecture.md §5, milestone M5): vectors under **embedding keys**,
each in a declared **embedding space** (a model version), stored as rows under their entity, with the engine's
coefficient; **scoring** in four modes; a **flat** index and an **HNSW** index with re-scoring and filtering, its
recall measured against flat; and **several embedding versions** per semantic index, synchronous ones enforced at
commit, with a default switched in one catalog commit. Still one node, no network.

It needs no protocol change. A vector is a row, written and read through the same transactions; the HNSW index is
derived from those rows, never a source of truth, and every answer it gives is checked against the rows' visibility.
So there is no proof step; the vector fuzzer's flat evaluator and the recall tests are the specification.

Asynchronous versions (embedders, the coverage watermark, conditional writes that refuse stale vectors) need the
changefeed and streamed micro-commits, so they stay in M7 (§2).

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards with this slice's new rules
   (§9), each shown red on a planted violation.
2. **Native.** `mvn -Pnative verify` builds `knowledge-acceptance` with **empty** reachability config. Its workload
   declares two embedding versions over its entities (one `float32`, one `int8`), writes vectors with their entities,
   switches the default, and runs nearest-neighbour queries (flat and HNSW, filtered, each scoring mode) and a
   traversal ranked by similarity, as a native binary, through a kill and a restart.
3. **Exact scores.** Every scoring mode, for every element type, gives the same bits as the reference kernel's fixed
   reduction order (§4), on any dimension count, checked against golden values and against a `BigDecimal` evaluator
   within the error the order allows. `int8` dot products are exact.
4. **Flat is the truth.** The vector fuzzer (§8.4) writes random vectors (zero vectors, duplicates, near ties) and
   runs random nearest-neighbour queries, filtered or not, over traversals or not, and every flat result equals a
   naive evaluator's at the same snapshot, ties broken by entity ID.
5. **HNSW is good enough and never wrong about visibility.** Recall@10 of each HNSW metric against flat is at least
   0.95 on embedding-like data at the default parameters (decided 2026-12-01; see §8.2); every row it returns is
   visible at the query's snapshot, with the vector that snapshot sees; and a filtered query returns `k` rows
   whenever at least `k` rows qualify.
6. **Versions keep their promises.** A synchronous version refuses a commit that inserts an entity, or changes a
   source field, without the vector; a `building` version is filled by ordinary transactions and refuses to become
   `active` while any entity of its types lacks a current vector; switching the default is one commit, before which
   every query sees the old default and after which every query sees the new.
7. **The index survives.** After a crash at any write or force, the HNSW index is loaded from its file and caught up
   from the log, or rebuilt from the rows when its file is missing or corrupt, and then holds exactly the committed
   vectors: slice 1's crash suite with vector rows.
8. **Declarations.** Each refusal of §7.1 is a compile error with a clear message; registering a changed space
   behaves as §7.2 says, tested change by change.

---

## 2. Scope

**In:**

- `@Embedding` declarations on an interface (one per version): the embedding key, the entity types it applies to,
  the source fields, the element type and dimension count, whether it is synchronous, its HNSW indexes and its
  settings. Compiled by the processor into a space metamodel, listed in the package schema, registered, and stored
  in the catalog.
- Element types `float32`, `float16` and `int8` (with its scale). A space's vectors are stored as rows of a hidden
  table per space and type, children of their entity: deleted with it, loaded by one range read.
- The coefficient, computed by the engine on every write; scoring modes `dot`, `cosine`, `l2` and `l2_unit`, with
  scalar kernels in one fixed reduction order.
- Writing vectors in transactions (`Txn.embed`, `unembed`, reading an entity's vectors), the instruction, and what a
  vector was computed from, so staleness is known.
- Embedding versions: several live per type; synchronous versions enforced at commit; the life cycle `building` →
  `active` → `default` → `retired` → dropped; the default switched by one catalog commit; per-version settings.
- In the plan IR: `Nearest` (the `k` best rows of an input by similarity to a query vector, binding the score) and a
  `similarity` expression, usable in sorts, filters and projections, over traversals too.
- The flat index (exact) and HNSW (approximate), built for one metric each, with over-fetch and exact re-scoring for
  other modes, `dot` by augmentation, filtered search (pre-filter or filtered traversal), its files, and its
  maintenance by a step. `EXPLAIN` and audit records name the path and the version.
- The typed API: space metamodels (`DocV1_.SPACE`), `Query.nearest` and similarity in `orderBy`.
- A check of the JDK Vector API under native-image, recorded for architecture §17 Q6; not adopted in this slice.

**Out, and where it goes:**

| Not in slice 4 | Where |
|---|---|
| Asynchronous versions: embedders, backfill by changefeed, coverage watermark, stale-refusing conditional writes (§5.5) | M7, with the changefeed and streamed micro-commits |
| SIMD kernels (the Vector API, or native kernels in an optional module) | When Q6 is settled; they must reproduce §4's reduction order bit for bit |
| `binary` element type (1 bit per dimension), product quantisation | Later |
| Row-level security inside a vector search (architecture §5.3, §12.2) | M6; this slice leaves the filter hook in the search |
| Per-group top `k` (the best `k` neighbours *per* start in a steered traversal) | With window functions; here a ranking is over the whole result |
| Remote vector indexes on index nodes, index watermarks across nodes (§11.3) | M10 |
| Entity resolution as an operation (match or create) | A client pattern over `Nearest` and the version's threshold here; an operation later |
| Slice R (the shard on `vexelray-runtime` daemons) | Its own slice, already planned; this slice adds one step for it to host (§7.6) |

---

## 3. Rules that hold for the whole slice

Slices 1 to 3's rules hold unchanged: libraries own no threads, no reflection or runtime discovery, the outside is
behind interfaces, every file format is versioned and checksummed, the processor is the only place types are
inspected, queries are data, the engine re-analyses every query. In addition:

- **Rows are the truth; the HNSW index is derived.** It can be thrown away and rebuilt from the rows at any time, and
  every row it returns is checked against the snapshot. Losing it costs time, never data.
- **One reduction order.** Every kernel that scores or measures vectors follows §4's order, so the same inputs give
  the same bits on every machine and in every build. A faster kernel is admitted only by reproducing the reference
  kernel's bits.
- **The engine runs no models.** Clients supply vectors; the engine stores, checks and scores them (architecture §17
  Q15).
- **A filter never quietly shrinks a result.** A nearest-neighbour query with a filter returns `k` rows whenever `k`
  qualify, whatever path the planner chose; an approximate path that cannot is abandoned for an exact one, and the
  audit says so.

---

## 4. Decisions taken for this slice

The author decided the first four (2026-11-30); the rest are provisional defaults, cheap to revisit, recorded in
architecture.md §17.

| Question | Decision for slice 4 |
|---|---|
| How an embedding space is declared | **Decided: `@Embedding` on an interface**, one per version, like `@Graph`: `@Embedding(key = "doc@v1", of = Doc.class, from = {"title", "body"}, type = FLOAT32, dims = 384) interface DocV1 {}`. The processor checks it and generates `DocV1_`, a typed space; `Ddl.createEmbedding` does the same at run time. A new version is a new interface beside the old. |
| SIMD and determinism (§17 Q6, Q13) | **Decided: scalar kernels, one fixed reduction order.** `float32` and `float16` (widened to `float32`) are summed in 8 accumulators, element *i* into accumulator *i* mod 8, each product and sum rounded to `float32` with no fused multiply-add, the accumulators combined as (0+4, 1+5, 2+6, 3+7), then (0+2, 1+3), then (0+1). `int8` is summed exactly in `int32` and scaled once at the end. A step checks the Vector API under native-image and records the result for Q6; no SIMD kernel is adopted. |
| How HNSW is stored | **Decided: its own files**, as architecture §9 says: versioned, checksummed, holding the layers and the timestamp they cover, caught up from the log on open, rebuilt from the rows when missing or corrupt. |
| How much of embedding versions | **Decided: synchronous versions only**, several live per type, enforced at commit, with staleness recorded, the default switched by one catalog commit and the life cycle from `building` to dropped, `building` filled by clients in ordinary transactions. Asynchronous versions are M7. |
| Where vectors live | **One hidden table per space and entity type**, hierarchical under the type, its row key the entity's (at most one vector per entity per key): the raw vector, its scale (`int8`), its coefficient, its instruction and its source digest. Loading an entity's vector in a space is one read; deleting the entity deletes it as part of the subtree. |
| What a vector was computed from | **A digest of its sources**: a 64-bit hash of the encoded source fields and the instruction, written with the vector. It is stale when the digest no longer matches the entity's current sources. This refines architecture §5.5's "entity version": an edit to a field that is not a source does not make a vector stale. |
| Scores | **Computed in `float32`, returned as `float8`** (widened exactly). Similarities (`dot`, `cosine`) rank descending, distances (`l2`, `l2_unit`) ascending; ties rank by entity ID ascending. A zero vector has coefficient 0 and is left out of `cosine` and `l2_unit`. |
| The query vector | **Of the space's element type and dimension count**, carrying its key; a mismatch is refused at analysis. An `int8` query carries its own scale, so `int8` scoring stays exact. |
| One type per search | **A space may apply to several entity types; a search covers one.** As for graph steps (slice 3 §4), a mixed search waits for union shapes. |
| How HNSW keeps up | **A step applies committed vector changes** in commit order and publishes the index's watermark. A query at a snapshot above it scores the not-yet-applied tail flat and merges it with the index's answer, so a query never waits for the step. |
| MVCC in HNSW | **Each node is one version of one entity's vector, visible from its commit until the commit that replaced or deleted it.** Superseded nodes stay as routing until the GC horizon passes them; an index whose dead nodes exceed a fraction (default ½) is rebuilt by the step. |
| Filtered search | **Pre-filter when the filter's estimated rows are few** (default: at most 2,000, or a tenth of the vectors), scoring them flat; **otherwise a filtered traversal** whose candidate list grows until `k` visible, qualifying rows are found or the graph is exhausted, then flat. |
| HNSW parameters | **M = 16, efConstruction = 200, ef = max(2k, 128)** (decided 2026-12-01, was 64), per index, set in the declaration; over-fetch for a mode other than the index's metric is 4k, re-scored exactly. |
| Life cycle | **`building`** (not enforced, not queried by default, filled by clients); **`active`** (enforced; reached only when every entity of its types has a current vector, checked in the DDL's commit); **`default`** (one per base name, `doc` for `doc@v1`, chosen by a query naming only the base); **`retired`** (not enforced, refused to queries at snapshots after it); **dropped** once no snapshot within R can read it. |
| Limits | **At most 4,096 dimensions; `k` at most `query.maxRows`;** a search holds at most `query.maxRows` candidates and fails with `QueryTooLarge` past it. |

---

## 5. Modules

One new module, `knowledge-index-vector` (architecture §14 names it): element codecs, the kernels, the flat search,
HNSW and its file format. It depends on `knowledge-api`, `knowledge-encoding` and `knowledge-storage` (for `FileIO`),
and nothing above. What else changes:

| Module | Changes |
|---|---|
| `knowledge-api` | `@Embedding`, `@Hnsw`; `ElementType`, `ScoreMode`, `Vec` (a query or stored vector value); `EmbeddingDef`; `SpaceType` and `Space<T>` for generated code; `Schema.embeddings()`; `Txn.embed`, `unembed`, `vector`; `Rel.Nearest`, `Expr.Similarity`; `Query.nearest`, `Space.similarity(...)` for `orderBy`; `Ddl.createEmbedding`, `dropEmbedding`, `setEmbeddingState` |
| `knowledge-processor` | `@Embedding`: checks, space definitions, space metamodels, schemas listing spaces |
| `knowledge-expr` | `Nearest` and `Similarity` in the IR's text and binary forms; `Similarity`'s typing and evaluation through the kernels |
| `knowledge-txn` | `$embedding` rows in the catalog (system object 9); the hidden vector tables; synchronous enforcement and the `active` check at commit; the vector step's feed of committed vector changes; the log kept back to the oldest index checkpoint |
| `knowledge-query` | Analysis of `Nearest` and `Similarity`; vector paths (flat, HNSW, pre-filter, filtered traversal, re-score); `EXPLAIN` |
| `knowledge-exec` | The nearest operator (top `k` with ties by ID), the tail merge, similarity in expressions |
| `knowledge-shard` | The HNSW indexes opened, caught up and checkpointed; the vector step among `Shard.steps()` |

---

## 6. The API (indicative)

```java
@Entity record Doc(@Id Ref<Doc> id, String title, String body, @Nullable Ref<Team> team) {}
@Entity record Chunk(@Id Ref<Chunk> id, @Parent @OnDelete(CASCADE) Ref<Doc> doc, String text) {}

@Embedding(key = "doc@v1", of = Chunk.class, from = "text", type = FLOAT32, dims = 384,
           indexes = @Hnsw(metric = COSINE), threshold = 0.82)
interface DocV1 {}

@Embedding(key = "doc@v2", of = Chunk.class, from = "text", type = INT8, dims = 768,
           indexes = {@Hnsw(metric = COSINE), @Hnsw(metric = DOT)}, state = BUILDING)
interface DocV2 {}

engine.register(KbSchema.INSTANCE);         // the package's types and its spaces

try (Txn t = engine.begin(TxnOptions.snapshot())) {
    Ref<Chunk> c = t.newRef(Chunk_.TYPE);
    t.put(new Chunk(c, doc, "Ships are steered by rudders."));
    t.embed(DocV1_.SPACE, c, Vec.float32(embedding), "Represent this passage for retrieval");
    t.commit(CommitOptions.none());          // refused without the embed: doc@v1 is synchronous
}

try (Txn t = engine.begin(TxnOptions.snapshot())) {
    Vec q = Vec.float32(queryEmbedding).in(DocV1_.SPACE);
    // The ten chunks nearest q among one team's documents: k after the filter.
    Result<Chunk> hits = t.query(Query.from(Chunk_.TYPE).where(Chunk_.doc.in(teamDocs))
            .nearest(DocV1_.SPACE, q, ScoreMode.COSINE, 10));

    // Steered by meaning: the chunks of documents cited by the best hit's document, ranked by similarity.
    Result<Chunk> steered = t.query(Query.from(Doc_.TYPE).where(Doc_.id.eq(best))
            .hop(Kb_.cites).hop(Kb_.chunks)
            .orderBy(DocV1_.SPACE.similarity(ScoreMode.COSINE, q).desc()).limit(5));

    // As IR: the score bound, and the version named exactly.
    QueryResult r = t.query(IrText.parseRel("""
            (nearest (scan chunk c) c doc@v1 cosine (vec float32 384 "...base64...") 10 s)"""));
}

engine.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.ACTIVE));     // refused until every chunk has one
engine.ddl(Ddl.setEmbeddingState("doc@v2", EmbeddingState.DEFAULT));    // "doc" now means doc@v2
```

- `Rel.Nearest(input, source, space, mode, query, k, scoreAs)`: the `k` best rows of `input` by the score of
  `source`'s vector in `space` against `query`, best first, ties by ID; rows whose entity has no vector in the space
  are left out. `scoreAs` binds a one-column source holding the score (`float8`). `space` is a key (`doc@v1`) or a
  base name (`doc`, the default version at the query's snapshot).
- `Expr.Similarity(mode, space, source, query)`: the score of `source`'s vector, `null` when it has none.
- The untyped API: `Txn.embed(table, id, space, vec, instruction)`, `unembed`, `vector`; the DDL calls above.

---

## 7. Design, by component

### 7.1 Declarations (`knowledge-api`, `knowledge-processor`)

For each `@Embedding` interface the processor checks and generates `<Interface>_`: the space's `SpaceType` (its
`EmbeddingDef`: key, entity types, source fields, element type, dimensions, synchronous or not, initial state, HNSW
indexes with their parameters, settings) and `SPACE`, a `Space<T>` typed by the entity type it applies to (a space
over several types gets one field per type, `SPACE_CHUNK`, `SPACE_DOC`). The package schema lists it.

It refuses, at compile time: a key that is not `<base>@<version>` of lower-case names; two spaces with one key in a
package; a type in `of` that is not an entity (an `@Edge` is one); a source field that is not a component of every
type in `of`, or is a `Ref`'s target rather than the reference; dimensions outside 1 to 4,096 (which also keeps an
`int8` dot product within `int32`: 4,096 × 128² < 2³¹); two HNSW indexes with one metric; parameters out of range; a
`state` other than `BUILDING` or `ACTIVE` at declaration.

### 7.2 Spaces in the catalog (`knowledge-txn`)

A space is a row of `$embedding` (system object 9, format 1), keyed by key, holding its `EmbeddingDef` and its state.
Registering a schema writes its spaces in the schema commit, creating each one's hidden table per type
(`$vec:<key>:<table>`, an extension of the type) and its HNSW indexes. The analyser reads spaces at the query's
snapshot, like graphs.

Registration of a changed space: adding or removing an HNSW index registers (an index is built, or dropped); a change
of settings or of the threshold registers; any change to the key, types, sources, element type or dimensions is
refused (a new model is a new version, with a new key). A space and the tables it names cannot change under each
other: the same guards as slice 3's graphs (a table a space applies to cannot be dropped while the space exists).

State changes are DDL commits. `active` reads every entity of the space's types and its vector, refuses if any is
missing or stale, and guards those ranges, so a write racing the check ends one of them in a conflict. `default`
demotes the previous default of the base name to `active` in the same commit.

As built in V1 (§7.1, §7.2):

- **A space's vectors of one type are an extension of it**: `$vec:<key>:<table>`, with columns `vec` (bytes),
  `coef` (`float8` holding a `float32`), `instruction` and `digest` (`int8`). An extension's rows are keyed by the
  entity's key, at most one per entity, and are deleted with it, which is what §4 asked of "hierarchical under the type"
  without a second ID per vector. `EmbeddingDef.storageTable` makes the definition.
- **System tables are `TableDef`s with a `$` name** (`$`, then lower-case letters, digits, `_`, `@` and `:`, at most
  400). Only a table's own name may be one; a reference or base may not name one. The rule that no user takes such a
  name moved from the name check to the engine: creating, dropping or changing a `$` table by DDL, or registering a
  type with one, is refused.
- **`$embedding` is system object 9**, rows of format 1 keyed by key: the tables, sources, element type's code,
  dimensions, synchronous or not, each HNSW index (metric by name, m, efConstruction), the threshold's bits if any, and
  the state by name. The catalog's schema at a snapshot includes the spaces; its cache key adds their versions.
  `Engine.embedding(key)` gives a space now, in its state now.
- **Creating a space** (by DDL or registration) creates its vector tables and guards the `$table` rows of its entity
  tables; `dropTable` guards all of `$embedding` and refuses a table a space applies to, so a space and a drop of its
  table do not both commit (tested by racing them; planting the missing guard fails it). Dropping a space drops its
  vector tables.
- **Registration** writes a new space in its declared state, and a stored one only when its indexes or threshold
  changed, keeping the stored state; a change of tables, sources, element type, dimensions or synchronicity is refused,
  each named, with "a new version, with a new key". Stored spaces a schema does not list are left, as graphs are.
- **The processor** writes `<Interface>_` with `TYPE` (a `SpaceType`) and `SPACE`, a `Space<T>`, or `SPACE_<TABLE>`
  per type when a space applies to several. A source must be a component of every type that is a column of its own
  (not an embedded record). A space is declared `ACTIVE` (the default) or `BUILDING`.
- **Not yet:** declaring a new space `ACTIVE` over a table that already has rows is accepted; V2's `active` check
  (§7.2) will refuse it until every entity has a vector. Nothing stops a transaction writing a vector table directly
  yet; V2 makes `embed` the only way. (Both done in V2.)

### 7.3 Writing vectors (`knowledge-txn`, `knowledge-index-vector`)

- `embed` writes the space table's row under the entity: the encoded vector (little-endian elements, `float16` as
  its bits), the scale for `int8`, the coefficient computed in §4's order (1/√‖v‖², 0 for a zero vector), the
  instruction, and the source digest of the entity as this transaction sees it. The entity must exist in the
  transaction's view, and the vector must match the space's element type and dimensions.
- At commit, for each entity row the transaction inserts, or updates with a change to a source field, and each
  synchronous space in state `active` or `default` over its type: the transaction must also write that space's vector
  for it, with the digest of the row it commits; otherwise the commit is refused as a constraint violation naming the
  space and the entity. Deleting an entity deletes its vectors (its subtree). `unembed` is refused for a synchronous
  space unless the entity is deleted in the same transaction.
- `vector(space, ref)` reads an entity's vector at the snapshot, with whether it is stale.

As built in V2 (§7.2's life cycle, §7.3):

- **The API.** `Txn.embed`, `unembed` and `vector` take a table, an ID and a key, with typed overloads taking a
  `Space<T>` and a `Ref<T>`; `vector` gives an `Embedded(vec, instruction, stale)`. `Txn.embedding(name)` reads a
  space at the snapshot, by key in any state, or by base name as the base's default. `Ddl.setEmbeddingState` moves
  a space along its life cycle. `knowledge-txn` now depends on `knowledge-index-vector`, and the guards allow it.
- **The vector row.** `embed` checks the space (it exists, applies to the table, is not retired), the vector's
  element type and dimensions, and that the entity exists in the transaction's view. It then writes the encoded
  vector, the coefficient as `Scoring` computes it, the instruction, and the digest of the entity as the
  transaction sees it then. Clients cannot `insert`, `update` or `delete` a `$` table; reading one is allowed.
- **The digest, format 1**, is XXH64 (seed 0) of: the byte 1; the source columns in the space's order, encoded as one
  `RowCodec` row with their types in the entity's table; then 0 for no instruction, or 1 and the instruction in
  UTF-8. XXH64 is `XxHash64` in `knowledge-index-vector`, checked against its published values, including one long
  enough for the 32-byte stripes.
- **Enforcement at commit.** The transaction remembers each row as it was before its first write to it. For each
  entity row it commits that it inserted, or whose sources differ from that first state, every enforced space
  (synchronous, `active` or `default`) over its table needs a vector row written in the same transaction whose digest
  matches the committed row. So embedding and then changing a source is refused ("embed it after the change"); a
  change to a column that is not a source needs nothing. A vector row of an enforced space that is deleted while its
  entity stays is refused. Deleting the entity deletes its vectors, since they are extensions.
- **A space becoming enforced rewrites the catalog rows of its tables**, unchanged. This happens when a synchronous
  space is created `active` or leaves `building`. Every transaction writing a table guards that table's catalog row,
  so a writer whose snapshot is before the change cannot then commit an entity without its vector. This is the
  mechanism that makes "a write racing the check ends one of them in a conflict" hold for writers that began before
  the check.
- **The `active` check** reads every row of each entity table and of its vector table at the DDL's timestamp, and
  guards both ranges. It refuses, naming the first entity without a vector or with a stale one. Tables the commit
  creates are empty and pass. It runs when a space leaves `building` for `active` or `default`, and when a space is
  created `active` by DDL or registration, so V1's gap is closed. A refusal ends `ConstraintViolated`, as a failed
  online build does.
- **The life cycle.** A space is created `building` or `active`; `default` and `retired` are set afterwards. It
  moves out of `building` to any later state, between `active` and `default` either way, and from any state to
  `retired`. Nothing returns to `building`, and nothing leaves `retired`. Setting the state a space already has
  commits nothing. `default` writes the base's previous default as `active` in the same commit and guards all of
  `$embedding`, so two switches cannot both commit. A retired space takes no `embed`, is not enforced, and still
  allows `unembed`.
- **Tests** are in `VectorTest` (8):
  - Storage and restart: the coefficient (0 for a zero vector), the instruction, and own-write reads.
  - `embed`'s refusals, and direct writes to a vector table refused.
  - Synchronous enforcement: insert, source change, embedding before the change, a non-source change, `unembed`,
    and deletion of the entity and its parent.
  - `building` to `active`: refused while a vector is missing or stale, then enforced. A new `active` space over
    rows is refused by both DDL and registration.
  - The default switch between two snapshots, and the moves and retirement rules.
  - Two races. A writer that began before an activation is refused when it commits. With a manual driver and a
    priority writer, a writer that commits after the activation's read makes the activation fail.
  - Plants, each caught: removing the catalog rewrite fails the first race and the 40-round random race; removing
    the check's range guards fails the second race 3 times out of 3 (the random race never caught it); ignoring
    source changes fails the enforcement test.

### 7.4 Kernels and flat search (`knowledge-index-vector`)

- Element codecs: `float32`, `float16` (`Float.float16ToFloat` and back, round to nearest even), `int8` with a
  `float32` scale. A stored vector is decoded per block, never per element call.
- Kernels for dot, squared L2 and the norm, in §4's order; `cosine` = dot · *c_a* · *c_b*; `l2_unit` = √ of the squared
  L2 of the unit vectors, computed element by element in the same order; `l2` = √ of squared L2. The `int8` kernels
  accumulate exact `int32` products and apply the scales once.
- Flat search reads the space table's rows at the snapshot (the transaction's own writes included), scores each, and
  keeps the best `k` in a bounded heap, ties by ID.

As built in V0:

- **`knowledge-index-vector`** holds `Kernels` (the reference kernels: dot, squared norm, squared L2 and squared L2 of
  scaled vectors for `float`; exact dot, norm and L2 for `int8`), `Scoring` (the coefficient and the four modes, `NaN`
  where a zero vector has no score) and `Elements` (the stored encoding: little-endian, the `int8` scale first). Its
  package is `dev.vexelray.knowledge.vector`; the guards now take a module's package from the last part of its name.
- **`knowledge-api`** gains `ElementType` (permanent codes), `ScoreMode` and `Vec`, an immutable vector with 1 to 4,096
  finite elements; `float16` is held as its bits and widened exactly, and `Vec.float16Rounded` rounds to nearest even.
- **`int8` with two different scales:** `l2` cannot stay exact, so the elements are widened (one rounding each) and
  scored as `float32`; with equal scales it is exact, scaled once. `dot` and the norm are always exact, then scaled.
- **Tests** (`KernelsTest`): every kernel equals a plain reference of the order bit for bit at 1 to 4,096 dimensions;
  an input that sums to 1 in this order and to 0 left to right or pairwise; the error against exact `BigDecimal` sums
  within the order's bound; `int8` exact against `long` at the extremes; every binary16 value round-tripped; and the
  bits of every mode for each element type pinned. Planting a sequential combination fails three of them.
- **The Vector API check (Q6)** is recorded in architecture.md §17 Q6: bit-identical in this order and builds with
  empty config, about 4× faster on the JVM, about 14× slower under native-image. Scalar stays.

### 7.5 HNSW (`knowledge-index-vector`)

- One graph per declared metric: layers chosen by a level drawn from `Entropy`, neighbours by the standard heuristic,
  `M` per layer (2M at layer 0). Nodes are vector versions: entity ID, element data, coefficient, and the commit
  timestamps from which and until which they are visible.
- `dot` indexes use the augmentation of §5.3: each vector gains a dimension √(N² − ‖v‖²) for N the largest norm seen,
  and the query a 0. N only grows; when it does by more than a set fraction the step rebuilds the index.
- A search at snapshot S walks the graph, keeps only nodes visible at S whose entity passes the filter (a callback,
  where M6's row-level security will also go), re-scores candidates exactly from their elements in the query's mode,
  and returns the best `k`. A mode other than the metric over-fetches 4k and re-scores.
- **Its file:** a header (format version, space, metric, parameters, covered timestamp, node count), the nodes and
  their adjacency per layer in blocks, each block checksummed, and a trailer; written to a new file and switched by
  the shard's manifest, so a crash mid-write leaves the previous one.

### 7.6 Keeping it current (`knowledge-txn`, `knowledge-shard`)

- The sequencer, as it applies a commit, appends that commit's vector-table writes to each space's **pending list**
  (in memory, in commit order). The **vector step** takes them off, applies them to each HNSW index, advances its
  watermark, checkpoints the index file now and then (by changes applied and by time), and rebuilds an index whose
  dead fraction or `dot` norm has outgrown it. It is a `Step` like the builder: slice R's daemons host it with the
  other four.
- The log is kept back to the oldest checkpoint any index has not yet covered; on open, each index is loaded and its
  pending list refilled from the log after its checkpoint. A missing or corrupt file, or one of another format, is
  rebuilt from the space table in the step, and queries score flat until it is done.
- A query at S with the watermark W below S reads the pending changes in (W, S] and scores them flat: an entity
  changed in the tail takes its tail version (or none, if deleted), the rest take the index's answer.

As built in V4 (§7.5 in memory, §7.6 without files, the HNSW paths of §7.7):

- **`HnswGraph`** (`knowledge-index-vector`) follows Malkov and Yashunin.
  - It selects neighbours with the heuristic, keeping pruned candidates to fill each list. M links per node above
    layer 0 and 2M at layer 0.
  - Levels are drawn from `Entropy`. That interface is new, in `knowledge-time` beside `PhysicalClock` (`CLAUDE.md`
    names it, but nothing had needed randomness before). Each graph is seeded from XXH64 of its vector table and
    metric, so a build from one sequence of changes is the same everywhere.
  - Navigation uses the reference kernels: squared L2; squared distance of the unit vectors for `cosine` and
    `l2_unit`, which leave zero vectors out; and squared L2 over augmented vectors for `dot`.
  - Nodes are versions with `[from, until)`. A superseded node keeps routing; a search accepts only nodes visible
    at its snapshot.
- **`dot` needs N before a bulk load.** If N grows while the graph is filled, early nodes keep a smaller
  augmentation; recall at 20,000 clustered vectors was 0.41 that way and 0.999 after a rebuild against one N. A build
  therefore reserves the largest norm first (`reserveNorm`). Growth of more than a tenth afterwards makes a rebuild
  due.
- **Rebuilds.** One is due when more than half the nodes ended at or before the GC horizon, so the rebuild can drop
  them. Counting dead nodes that a snapshot can still see would keep it due forever: the rebuild would keep them, and
  the step would never go idle. The step checks only after applying changes. After a rebuild, the index's build
  timestamp rises to the horizon.
- **The feed** (`VectorIndexes`, `knowledge-txn`). `Sequencer.applied` is told each published batch after it is
  applied and before reads at it are let through. Writes to vector tables go on per-table pending lists. `$table`
  writes keep the set of vector tables current in the same order, so the first vectors of a new space are not missed.
- **The vector step** is the shard's fifth `Step`, `vectors`. In each call it does one of these:
  - refreshes from the catalog after a catalog write;
  - builds one index from its table's rows at the applied watermark B, dropping pending changes at or below B;
  - applies up to 1,000 pending changes per index, never splitting a commit, and advances the watermark, to the
    latest fed commit once the list is empty.
- **A search at S** needs S at or above the index's build; otherwise there is no graph at that snapshot.
  - The tail is the pending changes at or below S, plus the transaction's own vector writes
    (`QueryReads.vectorSearch`).
  - The graph leaves the tail out. The executor scores the tail's versions at S flat and merges them.
  - The executor re-reads candidates' entities and vectors at S and re-scores them exactly, so the graph only decides
    what is looked at, never what is returned or its score.
  - It re-scores the first max(2·want, 64) of the beam, not just k: asking for exactly k let a tied entity with a
    higher ID win.
  - With no filter, the graph's walk reads no rows. A version the graph holds as visible at S is an entity that
    exists there, since its vector row is an extension of it, and the transaction's own deletes are in the tail. With
    a filter, each node the beam admits reads its entity's row once to apply the filter.
- **Paths.** Over a scan that is not a subtree, each declared index is a candidate, named by its plugin
  (`hnsw <metric> ef <ef>`), plus `over-fetch <4k>` when the metric is not the query's mode.
  - Cost is the plugin's estimate (HNSW: 4·ef + 50), doubled for an over-fetch, against 2 × the input's estimate for
    flat. So an unfiltered scan uses its index, and a filter served by an index stays flat (pre-filtering).
  - The search falls back to flat input if there is no index at the snapshot, or if it finds fewer than k. The audit
    line says which, for example `doc@v1 cosine hnsw cosine ef 128, fell back to flat input: 1 of 2 found`. On
    success it ends `: 6 scored, tail 0`.
- **Index plugins** (architecture.md §17 Q25, level 1). A vector index kind is a `VectorIndexPlugin`; each index it
  makes is a `NearestIndex`. Both live in `knowledge-index-vector`, and the shard is given them in `ShardSettings`
  (`withVectorIndexes`), never discovered. HNSW is the built-in one (`HnswPlugin`).
  - Declarations are `EmbeddingDef.VectorIndex(kind, metric, params)`. `@VectorIndex(kind, metric, params)`
    declares one on a space, beside `@Hnsw`, which is shorthand for kind `hnsw`.
  - `$embedding` rows are now format 2, holding each index's kind and sorted parameters. Format 1 rows still read,
    as HNSW.
  - Declaring or registering a space checks each index against its kind's plugin; a kind the shard has no plugin for
    is refused, naming the kinds it has.
  - An engine opened without the plugin a stored space names keeps the space and searches it flat.
- **Tests.**
  - `VectorIndexPluginTest`: a test plugin, an exact index of its own, is checked against declarations, built,
    kept current and searched, and named by `EXPLAIN` and the audit. Unknown kinds and bad parameters are refused, and
    an engine without the plugin searches the stored space flat.
  - `EmbeddingCatalogTest`: format 2 round-trips with indexes of any kind; format 1 rows read as HNSW.
  - `HnswRecallTest`, at the graph level:
    - the recall matrix (§8.2) on embedding-like data, with 5,000 vectors per build by default, `-Dhnsw.n=20000` for
      the plan's size and `-Dhnsw.stress=true` for the stress data;
    - filters of selectivity 1/2, 1/20 and 1/1000 giving k whenever k qualify;
    - versions seen only at their snapshots;
    - rebuilds dropping only what no snapshot sees, and not due again at once;
    - zero vectors left out of cosine.
  - `HnswTest`, with a manual driver holding the vector step back:
    - graph and tail match flat at each snapshot, and an old snapshot keeps its versions;
    - a transaction's own vectors count;
    - a space without a built graph is searched flat;
    - a filter leaving fewer than k falls back.
  - `VectorFuzzTest` now forces HNSW too. An HNSW plan must give k whenever k qualify, every row exactly as the
    snapshot has it, in order, with recall at least 0.95 over all its searches: 812 of 834 at the seeds used. A plan
    that falls back is checked exactly.
  - Plants, each caught: the pending tail ignored, and the transaction's own writes left out of the tail.

As built in V5 (§7.5's file, §7.6's checkpoints and recovery):

- **One file per space and entity type** (`IndexFileFormat`, `knowledge-txn`), not one per metric. It holds every
  graph of the space's indexes, because the build timestamp and the watermark belong to the space's indexes together.
  It is a run of CRC32C frames:
  - a header: magic `VXKV`, format 1, the vector table, the build and the watermark, and per graph its declaration
    (kind, metric, sorted parameters), the randomness it has drawn, and its length;
  - blocks of at most 64 KiB holding the graphs, each in its plugin's own format;
  - a trailer: the block count, the length and XXH64 of all of it, so a file cut at a block boundary is not whole.
- **A plugin's own format.** `NearestIndex.save(DataOutput)` and `VectorIndexPlugin.read(…, DataInput)`, both
  defaulting to "keeps no file". So `knowledge-index-vector` still depends on nothing but the API and time modules.
  - `HnswGraph` writes format 1 (format 2 since V6, §8.5): its parameters, the two norms, the entry point, and each
    node in insertion order (ID, from, until, level, elements as float bits, the `dot` augmentation, links per layer).
  - A node's coefficient and norm are computed again on load by the same kernel, so a graph read back is the same
    graph (`sameAs`), and written again gives the same bytes.
  - A read checks the declaration (metric, dimensions, m, efConstruction), each level, each link count, and that
    every link is in range and to a node at that layer.
- **Randomness carries on.** Each graph's `Entropy` counts its draws, and the file keeps the count. A graph read
  back is given a seeded `Entropy` advanced by that count, so later inserts draw what they would have drawn had it
  never been written. Determinism across replicas survives a restart.
- **The manifest names the file** (format 2; format 1 still reads). Each entry is a key (`vectors:<table id>`), the
  file number (`vix-<n>.vxi`) and the log position its catch-up starts at, its *hold*. `VersionStore` writes the file
  and forces it, syncs the directory, then switches the manifest and deletes the file it replaced. On open it deletes
  any index file the manifest does not name.
- **The log is kept** from the lowest of: the flushed position, every file's hold, and a *pin* the vector indexes
  give the store. Recovery reads from there too, and every commit it holds is fed to the pending lists as at runtime;
  a load or a build drops what it already holds.
  - The pin is the segment of the oldest pending change, or of the latest commit fed. A checkpoint's hold is the same
    position for its own table, so a hold is never in a segment already deleted. Without the pin, a first checkpoint
    taken with several batches still pending names a deleted segment, and the shard cannot open
    (`aFirstCheckpointWithChangesPendingFindsItsLog`, shown red with the pin removed).
- **When the step checkpoints** (`CheckpointPolicy` in `ShardSettings`): after a build or a rebuild, and otherwise
  every 10,000 changes, or every 60 s with at least one change. That is one file per call of the step. Graphs are
  written under the index's read lock, so searches go on.
- **On open**, the step loads each index from its file before anything else. It builds from the rows instead when:
  - the file is missing, damaged or of another format;
  - it is of another declaration, or another table;
  - it lacks a graph the shard has a plugin for, or the plugin reads it and leaves bytes over.
  An index of a kind that keeps no file is rebuilt on every open and its file, if any, forgotten.
- **Forgetting.** Once every index is loaded or built, files of spaces dropped or no longer indexed are forgotten:
  the manifest no longer names them, and they hold back no log.
- **Tests.**
  - `HnswFileTest`: every metric round-trips, and stays the same as a graph never written under the same later
    changes; an empty graph round-trips; another declaration, format, a cut, or a link out of range is refused.
  - `IndexFileFormatTest`: round trips across block boundaries; every cut and every flipped byte refused.
  - `IndexFilesTest` (storage): named files survive a reopen and others go; the log is kept from the oldest hold,
    file or pin, and released when it moves on; a format 1 manifest still reads.
  - `VectorFileTest`, with a manual driver:
    - a restart loads every index;
    - one held back while 300 commits are flushed and the log rolls is caught up from the log it held;
    - a damaged file, and then missing files, are rebuilt;
    - a dropped space forgets its file;
    - the pin case above.
    In each, every graph holds exactly the rows' vectors, and searches as flat does.
  - `VectorCrashTest` (§8.3): slice 1's crash suite with vector rows. It runs 30 seeds, a checkpoint every 1 to 30
    changes. In half of them `doc@v9` is created, built and first saved inside the crash phase. After recovery:
    every acknowledged insert is there, and every graph, loaded or rebuilt, holds exactly the rows' vectors.
  - Plant, caught: the manifest ignoring index files' holds (the catch-up loses the changes behind the flush).

### 7.7 Analysis, paths and execution (`knowledge-query`, `knowledge-exec`)

- `Nearest` resolves its space at the snapshot (the base name to its default, a `retired` version refused past its
  retirement), checks that `source` is an entity of a type the space applies to and that the query vector matches,
  and binds the score.
- Paths, by the input's shape:

| Input | Paths |
|---|---|
| A scan of the space's type, filtered or not | HNSW in the query's metric; HNSW of another metric with over-fetch and re-score; pre-filter (the filter's own access path, then flat); flat |
| Anything else (a traversal, a join) | Flat over the input's rows, each entity's vector looked up by key |

  The planner costs them (HNSW by ef and log of the count; pre-filter by the filter's estimate; flat by the count) and
  the `Chooser` can force each, as for scans and adjacency, so the fuzzer forces every alternative.
- A filtered traversal that ends with fewer than `k` while more qualify switches to pre-filtering and the audit
  records it. `EXPLAIN` names the path, the metric, ef and over-fetch; the audit records the version used, the path
  taken, the candidates scored and whether it fell back.
- `Similarity` evaluates by looking up the source's vector by key (once per entity per query) and scoring it.

### 7.8 The typed API (`knowledge-api`, `knowledge-processor`)

`DocV1_.SPACE` is a `Space<Chunk>`. `Query<T>.nearest(Space<T>, Vec, ScoreMode, k)` keeps `Query<T>` and ranks it;
predicates before it are the filter, and after it apply to the `k` rows. `space.similarity(mode, vec)` is an
expression for `orderBy` and `where`, over the stage's entity. Results stay `Result<T>`; the score is in the IR form
until typed tuples exist.

As built in V3 (§7.4's flat search, §7.7, §7.8):

- **The IR.**
  - `Rel.Nearest(input, source, space, mode, query, k, scoreAs)` and
    `Expr.Similarity(mode, space, source, query)`, where the space is a key or a base name.
  - `k` is at least 1. `scoreAs` may be left out; it binds one `float8` column, `score`.
  - The text form is `(nearest rel source space mode vec k score-as|-)` and `(similarity mode space source vec)`. A
    vector is written `(vec float32 4 "base64")`, the base64 of its stored encoding, which therefore moved from
    `Elements` into `Vec` (`encoded`, `decode`); `Elements` now delegates to it.
  - The binary form adds tag 14 (similarity) and tag 47 (nearest). A vector is written as its element type's code,
    the dimension count, then the length and the encoded bytes. Score modes have permanent codes 0 to 3.
  - The IR generator makes both nodes, so the random round trips cover them, and each refusal is tested.
- **Scores are `score(stored, query)`, in that order, always.** For `int8` the order matters, since the exact dot
  product is multiplied by the first scale and then the second. Swapping the operands is caught only by the fuzzer,
  through `int8` vectors with different scales.
- **Analysis** (`Spaces.resolve`).
  - A key names that version in any state except retired. A base name names its default.
  - The space must apply to the source's table, and the query vector must match its element type and dimensions.
  - `Similarity` reaches the analyser through a new `Scope.similarity` hook, so `knowledge-expr` takes no vector
    dependency. Its default refuses, so a check constraint cannot name a similarity.
- **Paths, both flat:**
  - `flat input` scores each input row's vector, read by key; any input can use it.
  - `flat space` scans the space's vector table and looks up each entity by ID, applying the scan's predicate to it.
    It is offered when the input is a scan that is not a subtree.
  - Costs are 2 × the input's estimate and 2 × a table scan, so `flat input` wins ties. The chooser can force either.
  - `EXPLAIN` names the space's key, the mode, k and the path, for example
    `nearest c doc@v1 cosine k 3 by flat space $vec:doc@v1:chunk as s`.
  - `AuditRecord.vectors` records, per search, the version, mode, path and the number of vectors scored.
- **The operator.**
  - It keeps a bounded heap of `k`. `k` above `query.maxRows` is `QueryTooLarge`.
  - Ties are broken by entity ID, then by arrival, so a traversal that reaches one entity twice keeps both rows, in
    input order.
  - Rows without a vector, or without a score (a zero vector under `cosine` or `l2_unit`), are left out.
  - Each vector is read once per query; a similarity uses the same cache.
- **The typed API.**
  - `Query.nearest(space, vec, mode, k)` acts on the current stage. `with`, `without` and `distinct` must come
    before it; a `where` after it filters its `k`.
  - `Space.similarity(mode, vec)` gives a `Score<T>` with `asc`, `desc`, comparisons and `isNotNull`. It is renamed
    with its stage like any column.
  - The kb fixtures gain a graph, `Kb` (`cites`, and `Chunk.doc` as `of`), for searches steered by traversal.
- **Tests.**
  - `VectorQueryTest` (6): each mode's ranking, ties and exclusions; the score binding; filters before and after;
    golden `EXPLAIN` for each path, over a subtree and over a traversal, with the audit lines; similarity in a
    filter, a sort, a projection and a check (refused); the analyser's refusals; default resolution; the typed API.
  - `VectorFuzzTest` builds three random worlds with vectors in three spaces and three element types, including zero
    vectors, duplicates and missing vectors. It runs 600 searches over scans, filters, subtrees, hops in, out and
    both ways, and bound edges, in each mode, with `k` up to two past the row count, forcing every path. Each result
    must equal the reference exactly, score for score; the reference ranks the rows the engine gives for the input
    alone, using the reference kernel. It also checks similarity in filters and sorts.
  - Three plants are each caught: ties by ID reversed, `flat space` skipping the filter, and the operands swapped.

---

## 8. Tests

### 8.1 Deterministic unit tests

- Kernels: golden bits for each mode and element type at dimensions 1, 7, 8, 9, 384 and 4,096; the order checked by
  inputs that cancel differently in any other order; `int8` exact against `long` arithmetic; the coefficient of a
  zero vector; `float16` round trips.
- The processor (`javax.tools`): each refusal of §7.1 as a compile error; a space metamodel compiles and is typed.
- The IR: round trips of `Nearest` and `Similarity` in both forms; the analyser's refusals (an unknown space, a
  vector of the wrong type or length, a source of another type, a retired version, `k` out of range).
- The planner: golden `EXPLAIN` for each row of §7.7's table and each fallback.
- Versions: synchronous enforcement (insert, source change, non-source change, delete, `unembed`); `active` refused
  with one entity missing or stale, and raced against a writer; the default switched between two snapshots.

### 8.2 Recall

Embedding-like data, 20,000 vectors at 128 dimensions, for each HNSW metric and each element type: recall@10 against
flat at least 0.95 at the default parameters; with filters of selectivity 50 %, 5 % and 0.1 %, `k` rows whenever `k`
qualify. Measured numbers are written into the plan when built.

*Changed 2026-12-01 (architecture.md §17 Q24).* The plan first named clustered (Gaussian blobs) and uniform data. In
all 128 dimensions both have no structure for an index to use: a query's neighbours are barely nearer than the rest,
so any approximate index must visit most of the data for high recall (at 5,000 uniform vectors, recall 0.997 took
visits to 4,400 nodes). Measured at 20,000 vectors, ef 64 gave 0.38 to 0.77 and ef 256 gave 0.90 to 0.98 for L2,
cosine and `l2_unit` and about 0.71 for `dot`. They stay as a stress case (`-Dhnsw.stress=true`), measured, not held
to the bar. The bar is held on embedding-like data instead: 50 Gaussian clusters in a 16-dimensional latent space,
projected to 128 dimensions with noise, as real embeddings have a low intrinsic dimension.

Measured (V4), ef = max(2k, 128), recall@10 over 40 fresh queries:

| Data | Vectors | float32 | float16 | int8 |
|---|---|---|---|---|
| embedding-like | 5,000 | 1.000 every metric | 1.000 every metric | 1.000 every metric |
| embedding-like | 20,000 | 1.000 every metric | 1.000 every metric | 1.000 every metric |

Builds at 20,000 took 6 to 10 s per graph (cosine and `l2_unit` the slower). `dot` has the least margin: a probe
with another seed gave 0.948 at ef 64 and 0.965 at ef 128, which is why the floor is 128 and not 64. The filters
gave `k` whenever `k` qualified in every case.

### 8.3 MVCC and durability

Writers update and delete vectors while readers hold old snapshots: every row an HNSW query returns is visible at its
snapshot with the vector that snapshot sees, and old snapshots keep finding superseded vectors until the horizon.
Slice 1's crash suite gains vector rows and a checkpointing index: after recovery the index holds exactly the
committed vectors (compared with the rows), from its file or rebuilt.

### 8.4 The vector fuzzer

Random vectors over two entity types (one hierarchical, one an edge type) in two spaces (`float32` and `int8`),
with zero vectors, duplicates and near ties; random `Nearest` over scans, filters, subtrees and traversals, each
mode, `k` from 1 past the row count; `Similarity` in filters and sorts. A naive evaluator scores every vector with
the reference kernel and sorts with ties by ID; every flat plan must equal it exactly, and every HNSW plan must agree
on every row it returns (score and visibility) and meet a recall bound.

### 8.5 Native

The acceptance workload's vector half, built native with empty reachability config, through slice 1's kill test. A
separate small native image using `jdk.incubator.vector` records whether the Vector API builds and runs under
native-image with empty config (Q6); it is a check, not part of the workload.

As built in V6 (§8.3 and §8.4 in full, §8.5, §9's guards 9 and 10):

- **The workload's vector half** (`VectorWorkload`, `knowledge-acceptance`). Two versions over `Product`:
  `product@v1` (`float32`, 8 dimensions, HNSW `cosine` and `l2`) and `product@v2` (`int8`, 8 dimensions, HNSW `dot`),
  both declared `building`.
  - It writes 100 products with both vectors, and three customers who each bought ten. Then it makes v1 `active`
    and the default.
  - It checks every vector, and searches each mode by the base name, the other version by key, filtered, and as a
    traversal ranked by similarity. The typed `Query.nearest` is searched too. Each search is checked against an
    exact reference (`Scoring`, ties by ID) and must take the path it expects: HNSW for scans, flat for the traversal.
  - Then it restarts, re-embeds 20 products, deletes 10, adds 10, makes v2 the default and checks again, and does so
    once more after another restart.
  - The kill test's writer adds a product with its v1 vector to every batch. After the kill, each product must be
    there with its vector, and must be found by HNSW as the reference finds it.
  - Plants, each caught: a filtered search checked against the unfiltered reference, and the killed writer's search
    checked in another mode.
- **The fuzzer in full** (`VectorFuzzTest.churnOldSnapshotsAndRestarts`). Three worlds of twelve rounds each.
  - Each round holds a snapshot with four searches and the reference for each. Then it commits churn: re-embeddings
    in every space, unembeddings of `doc@v2` and `meta@v1`, deletes and new chunks. In half the rounds the vector step
    is held behind the churn (`LocalDriver.hold`), so the graph answers with a pending tail.
  - It runs twelve fresh searches by every path. It then searches every held snapshot again, also by every path, and
    each must give exactly what its reference gave when it was taken.
  - A restart at round six loads both HNSW indexes from their files (checkpoints every 10 changes) and builds none.
  - At the seeds used, HNSW found every reference row: 2,199 of 2,199 under churn (35 searches with a tail, 67 of
    held snapshots), and 915 of 915 in the first fuzzer.
  - Plant, caught: the graph's walk accepting entities that are in the tail.
- **A zero vector found through a graph of another metric** (found by the churn fuzzer). A `cosine` or `l2_unit`
  graph cannot place a zero vector, so V4 left it out. A `dot` or `l2` search by over-fetch through that graph then
  could never return it, though those modes score it: 162 of 2,103 reference rows were missed under churn, and the
  22 of 834 that V4 recorded were mostly this too.
  - Now the graph keeps a zero vector as a node of level 0 with no links, which steers nothing.
    `NearestIndex.Found.unplaced` reports those visible at the snapshot and accepted by the filter.
  - The executor scores them with the tail in `dot` and `l2`, and not in `cosine` or `l2_unit`, where they have no
    score.
  - A zero query in a `cosine` or `l2_unit` graph has no direction. The graph answers nothing, so the search falls
    back to flat; before, it could return k unordered zero vectors.
  - `HnswGraph` writes format 2, which holds these nodes. A format 1 file is rebuilt from the rows. A read checks
    that a zero vector has no links and that nothing links to it.
  - Tests: `HnswRecallTest` and `HnswFileTest` at the graph level, and `HnswTest.aZeroVectorIsFoundThroughAGraphOfAnotherMetric`
    in the engine. The latter was shown red with the executor ignoring `unplaced`.
- **Guards 9 and 10** (`GuardsTest`). Guard 9 refuses `jdk/incubator/vector/*` classes and `Math.fma` or
  `StrictMath.fma` anywhere in main code. It is shown red on `PlantedSimd`, a test class compiled with
  `--add-modules jdk.incubator.vector` in `knowledge-architecture` only. Guard 10 holds generated space metamodels,
  recognised by the `SpaceType` they declare, to guard 6. It is shown red on a planted one naming the engine. The
  generated-code guard now also sees at least two spaces.

---

## 9. Architecture guards (`knowledge-architecture`)

Slices 1 to 3's guards hold. New:

9. No main code names `jdk.incubator.vector` or calls `Math.fma`/`StrictMath.fma`, until Q6 is decided otherwise:
   the reduction order of §4 is the only one. Shown red on a planted class doing each.
10. Generated space metamodels obey guard 6, recognised by the `SpaceType` they declare, as guard 8 does for graphs;
    shown red on a planted one naming the engine.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`.

| Step | Deliverable | Done when |
|---|---|---|
| **V0 Kernels** | `knowledge-index-vector` with the element codecs and the scalar kernels; the Vector API native check | §1.3; the Q6 result written into §17 |
| **V1 Spaces** | `@Embedding`, `EmbeddingDef`, space metamodels, `$embedding`, hidden vector tables, registration and DDL | Processor tests; registration tests |
| **V2 Writing vectors** | `embed`, `unembed`, `vector`; coefficient, digest, synchronous enforcement, the life cycle and default switch | §8.1's version tests |
| **V3 Flat search** | `Nearest` and `Similarity` in the IR, analysis, the flat path, the operator, `EXPLAIN`, audit, `Query.nearest` | Golden plans; the fuzzer on flat |
| **V4 HNSW** | The index in memory, the vector step and the tail merge, metrics, re-score, `dot` augmentation, filtered search | §8.2; the fuzzer with HNSW forced |
| **V5 Index files** | The file format, checkpoints, the log kept back, recovery, rebuild | §8.3 |
| **V6 Hardening** | The fuzzer in full, the workload's vector half native, guards 9 and 10 | §1 in full |

V0 is independent of V1 and V2. V3 needs V0 to V2; V4 needs V3; V5 needs V4; V6 needs all.

---

## 11. Risks

- **The tail merge under load.** A step that falls far behind makes every query score a long tail flat. The pending
  lists are bounded (a full list makes the step's work urgent, as the flusher's memtable does), and the audit records
  tail lengths so the cost is visible.
- **Scalar speed.** Without SIMD, flat search and re-scoring are several times slower than they could be. HNSW keeps
  the scored count small; the fixed order is what lets a SIMD kernel drop in later without changing a single result.
- **HNSW and MVCC.** Keeping superseded versions as routing nodes inflates the graph under heavy update. The dead
  fraction triggers a rebuild; a workload that rewrites every vector often may prefer flat, which the planner's cost
  should then choose.
- **The `active` check is a whole-space read.** Promoting a large building version reads and guards every row of its
  types in one DDL commit, which can conflict with steady writes. It can be retried; if it proves too coarse, the
  check moves to a build like slice 2's online index builds.

---

## 12. After this slice

M6 (auth) puts row-level security into the search's filter hook. M7 brings asynchronous versions on the changefeed.
Slice R hosts the vector step with the other four. SIMD kernels follow once Q6 is settled, held to §4's order.

---

## 13. Left for later

Filled in while building the slice.

- **Dropping a retired version automatically** once no snapshot within R can read it (§4's life cycle). V2 lets a
  retired space be dropped by `dropEmbedding` at any time. Refusing queries at snapshots after retirement comes with
  V3's analysis.
- **Similarity plugins and native element formats** (architecture.md §17 Q25, levels 2 and 3). Level 2's interface is
  designed with the index plugins, and built after V5. Level 3 waits until it is needed.
- **Tree-coded vectors** (§17 Q26): an experiment with the recall harness, as an index plugin. Not a slice step.
- **Bounding the vector step's work.** In V4 a whole index is built, or rebuilt, in one call of the step, and the
  pending lists are unbounded. The step should build in pieces, and a full pending list should make its work urgent,
  as the flusher's memtable does (§11).
- **`active` as an online build.** The check reads both tables in one DDL commit (§11's risk). If steady writes make
  it conflict often, it becomes a build, as slice 2's index builds are.
- **Streaming index files.** In V5 a checkpoint is built in memory, about twice the graphs' size, and a load reads
  the whole file. Both should stream block by block once indexes grow large. The format already allows it.
- **Checkpoints in pieces.** A checkpoint writes a whole index in one call of the step, like a build (the item above
  on bounding the step's work).
