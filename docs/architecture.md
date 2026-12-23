# VexelRay Knowledge Engine — Architecture

Status: **agreed design, 2026-11-17.** Decisions are stated as decisions; anything still undecided is in §17 *Open
questions*, not hidden in the prose. Work starts with [Slice 1: the single-node core](plans/slice-1-single-node-core.md).
The runtime the engine is built on is planned in `vexelray-runtime`'s
[docs/plans/clean-slate.md](../../vexelray-runtime/docs/plans/clean-slate.md).

The Knowledge Engine is a pure-Java, distributed database that holds **relational**, **graph** and **vector** data
behind one transaction model. It draws on Postgres and its extensions (pgvector, Apache AGE, logical decoding)
for ideas, but integrates them into the core instead of bolting them on.

It is used like JPA, not like JDBC: a typed, semantic object model first (§3.1). One **entity ID** (§3.4) names an
entity that is at once a row, a set of embeddings (§5) and a node or edge of a graph (§4).

---

## 0. Ground rules

| Rule | Consequence |
|---|---|
| **Pure Java, JDK-only core** (Java 25, like the rest of the stack). | No native libraries in the engine. Native code is allowed only behind an optional, replaceable module, and only once a back-of-the-envelope plan shows how it will be supported on all three critical operating systems: Windows, Linux and macOS. Shipping one OS first is fine if the others fail clearly until their support lands. |
| **No reflection, no runtime scanning.** | Codecs, row layouts and dispatch are generated at compile time or written by hand. Plugins are registered explicitly, not discovered by `ServiceLoader` magic that needs reachability config. |
| **Native-image is a first-class target.** | Every deployable (embedded library, server, client) must build with `native-image` and **no hand-written reachability config**, checked in CI from M0. |
| **One engine, three deployment modes.** | Embedded in-process, single server, and cluster are the same code with different wiring (§13). |
| **A network of portable daemons.** | The engine is built on `vexelray-runtime`: compile-time-fixed `@Daemon`s that talk only by messages, grouped into runtimes that spawn and connect to each other over elektro-Q (§11.0). |
| **Distribution is designed in from day one.** | Even a single node uses hybrid timestamps, a log, and watermarks, so going distributed is enabling code, not retrofitting a model. |

---

## 1. The central idea: one store, everything else is an index

There is exactly **one source of truth: the row store and its log.** Graph structure and vectors are *indexes over
rows*, maintained by the same transaction machinery as a B-tree.

```
                 ┌────────────────────────── one transaction ──────────────────────────┐
  client write → │  row versions (heap)  →  log record  →  B-tree │ graph │ vector idx │
                 └──────────────────────────────────────────────────────────────────────┘
```

What this buys:

- **"Always in sync" is structural, not a feature.** A graph node *is* a row (same identity). There is no second copy
  to drift from the original.
- **Atomicity across kinds of data is ordinary atomicity.** One commit record covers the row and every index entry.
- **One permission model.** Row-level security applies to graph traversal and vector search because they return rows.
  As built in M6, the row filter sits in the transaction's reads, under every query, hop and vector hit alike (§12.2).
- **One replication and change stream.** Remote indexes, replicas and client changefeeds all consume the same log (§11).

Nothing exists *only* in the graph: every node is an entity, and every edge is either a reference held by an entity
or an entity of its own (§4). So the rule has no exceptions.

---

## 2. Glossary

| Term | Meaning |
|---|---|
| **Entity** | A typed object stored as one row of its type's table. Nodes and edges are entities (§4). |
| **Entity ID** | The engine-assigned identity of every entity: timestamp, classifier, generator and sequence (§3.4). |
| **Reference** | A `Ref<T>` field holding an entity ID: a foreign key, and a many-to-one edge (§4.1). |
| **Edge entity** | An entity that maps a many-to-many edge between its source and target references, under its own ID (§4.1). |
| **Embedding key** | Names an embedding space. An entity holds at most one vector per key in its vector set (§5.1). |
| **Daemon** | A `vexelray-runtime` `@Daemon`: one thread, a mailbox, alive for its runtime's life, parked until told what to do. Fixed at compile time. Talks only by messages. |
| **Runtime** | A compiled set of daemons plus the host process that owns its main thread. The unit of deployment and of multiplicity: more shards means more runtimes, never more daemons in one. |
| **HLC timestamp** | Hybrid logical clock value: physical time plus a logical counter. Totally ordered. Every version and commit has one. |
| **Snapshot** | The HLC timestamp a transaction reads at. It sees every commit at or below it, and nothing above. |
| **Deadline X** | Maximum lifetime of a normal write transaction, from snapshot to commit arrival. Configurable. |
| **Read retention R** | How long old versions are kept for read-only snapshots. Configurable, separate from X. |
| **Shard** | One log with one sequencer, the owner of every key it holds. Holds placement units from any number of tables (§11.1). |
| **Placement unit** | What is placed and moved between shards: a hierarchy subtree, an entity with its edges and vectors, or a group used together. Mapped to shards by the placement directory (§11.1). |
| **Copy** | A log consumer filtered to some placement units: a full replica, a read copy of a few units, or an index node. Copies may overlap; ownership never does (§11.1). |
| **Closed timestamp** | An owner's promise that no commit at or below it will appear on a unit. Trailing, at, or leading the clock; the visibility knob (§11.1.1). |
| **Index node** | A node that hosts particular indexes for a table and serves queries on them (vertical distribution). |
| **Watermark** | "This node has applied every commit at or below T." Published by every log consumer. |
| **Gateway** | The node a client talks to. Plans, routes, merges, and keeps the client's clock in sync. |
| **Trusted client** | A client holding the `TRUSTED_CLOCK` privilege. Its timestamps are honoured within bounds (§6.2). |

---

## 3. Relational model

- **Tables, columns, types, rows**, with references (foreign keys), unique and check constraints. An entity type
  (§3.2) is a table.
- **Row identity is the entity ID** (§3.4). Every row has one, assigned by the engine on insert and never changed.
  Storage, indexes, the log, references and edges all refer to a row by it. A natural key (an email address, an
  ISBN) is a unique index, not the identity, so changing it never breaks a reference.
- **Built-in types (MVP):** `bool`, `int2/4/8`, `float4/8`, `decimal`, `text`, `bytes`, `uuid`, `date`, `time`,
  `timestamp(tz)`, `interval`, `json` (stored binary), arrays of scalars, and `id` (§3.4). Vectors are not a column
  type: each entity has a set of them (§5.1).
- **Type extension.** Custom types are a later extension point. Their codecs must be compile-time generated or
  hand-written, the same as built-ins.

### 3.1 Interface: a typed object model

**The engine is used like JPA, not like JDBC.** Applications work with entities (§3.2), references and edges (§4)
and vector sets (§5) as Java types; the engine is a semantic object model first, not a SQL server. What JPA does with
reflection, proxies and bytecode enhancement is done here at compile time or explicitly:

- **Entities are immutable records.** A change is an explicit write of a new value (`t.put(ship.withHull(h))`); there
  is no dirty checking.
- **A reference is a typed `Ref<T>`** holding an entity ID (§3.4). It is resolved explicitly or by a fetch plan the
  query declares, never by a lazy-loading proxy, so no query runs behind the caller's back.
- **A transaction is the unit of work.** Writes are buffered and sent at commit (§6.4), and its snapshot makes every
  read in it repeatable, which is what JPA's first-level cache approximates.
- **Queries are typed and checked at compile time**, and travel to the server as data (a plan IR), never as code.
- **The schema is the entity types.** The annotation processor generates each type's codec and catalog entry. The
  catalog (system tables, slice 1) is the server's record of every type clients have declared; a changed type is a
  schema change, checked for compatibility like an intrabuf schema (§13).
- **Pipeline:** analyse (names, types, privileges) → logical plan → physical plan → execute. Plans are plain data, so
  they can be shown, recorded and shipped between nodes (§11.5).

**The plan IR is the contract (§17 Q11, decided for slice 2).** A query is an IR value: plain data with a versioned
codec, holding no code. Slice 2 builds it with a typed Java API over the metamodel the processor generates, and the
engine re-analyses every query it receives. The language direction stays the protocol DSL's (§16.1), built on Pontif
and Cardinal: schemas are structs (§3.2), filters are refinement types the compiler has proved, and multi-dispatch on
typed signatures picks joins and access paths. A Cardinal front end compiles to the plan IR, whose predicates are the
fragment refinement types express, so the server can re-prove a client's query with its own notary instead of
trusting it, and the IR is the plan the audit records (§11.5). That front end is a later slice; it changes no engine
code.

**SQL is a compatibility layer, if it is built at all** (for JDBC and Postgres-wire tools, §17 Q4). It would expose
entity types as tables, graphs through SQL/PGQ (SQL:2023) `GRAPH_TABLE(g MATCH ...)`, and vector search through
pgvector-style operators, with a hand-written recursive-descent parser.

### 3.2 Entities

One primitive, `@Entity`, covers relational rows, ECS game state and knowledge-base nodes:

```java
@Entity
record Ship(Position position, Velocity velocity, Hull hull) {}
```

- **An `@Entity` type is a table, an entity is a row, and its fields are columns.** ECS calls the columns
  components; the API doesn't, so the word "component" keeps its `vexelray-runtime` meaning (`@Component`, an actor
  in the tick). An entity is data, never a daemon: anything with a thread is a daemon or a job, anything with an id
  is data. Every entity has an entity ID (§3.4) whose classifier names its base type, so gaining or losing
  components never changes it.
- **Gaining and losing components** follows Pontif's type extension: the components an entity *may* gain are
  declared ahead of time as extensions of its type. Gaining one is promotion and must supply the component's data;
  losing one is demotion and is always allowed. Every combination an entity can have is therefore known at compile
  time, so the processor can refuse promotion to an undeclared extension.
- **Storage per extension, by declaration.** Common, hot combinations get their own storage groups, laid out at
  compile time (the fast iteration of archetype ECS designs, without runtime discovery). Rare and tag-like
  components (`Burning`, `Selected`) are separate tables keyed by entity id, where having the component means a row
  exists. Queries look the same either way and resolve to storage at compile time through dispatch.
- **Systems** are daemons whose input is batches of entity columns, with a declared read/write set. The processor can
  prove that no two concurrently running systems write the same column, so they need no locks. Messages carry
  batches, never single entities, and the inner loops are SIMD over columns (§17 Q12, Q13).

### 3.3 Hierarchies (opt-in)

An entity type can declare a **parent**: its storage key is then its parent's storage key followed by its own ID
(§3.4), as in Megastore's
entity groups, Cloud Datastore's ancestor paths and Spanner's interleaved tables.

```
(customer 42)                     root
(customer 42, order 7)            child
(customer 42, order 7, line 3)    grandchild
```

- **Parent lookup** drops the last key part, with no index. **Child and subtree lookup** is one range scan, because
  the order-preserving key encoding places every descendant contiguously after its parent and nothing else in that
  range.
- **A subtree lives on one shard:** it is one placement unit (§11.1), so a transaction confined to one subtree never
  needs a cross-shard protocol. This is §11.2's co-sharding made structural.
- **Proofs are easier on a tree:** one parent per node and no cycles, so traversals terminate, properties hold by
  induction over subtrees (aggregates, invariants, access granted at a node covering everything below), cascading
  delete is one range, and every entity has exactly one path.
- **Moving an entity to a new parent changes its storage key**, though never its ID: a delete and re-insert of its
  whole subtree. Hierarchy is for stable parents (an order belongs to its customer forever); relationships that
  change are graph edges (§4).
- **Lookup by ID alone** needs an index from ID to storage key, since a bare ID does not name its parents. Every
  hierarchical type keeps one (§17 Q19).

The same entity can be in a hierarchy and in any number of graphs. Both are opt-in, per relationship. A game's scene
hierarchy is this tree: a transform system walks subtrees in key order, which is also the order it wants memory in.
Vector sets (§5.1) and co-located edges (§4.3) are hierarchies too.

### 3.4 Identity: the entity ID

Every entity, and so every row, node and edge entity, is identified by an **entity ID** the engine assigns on insert.
It never changes and is never reused.

| Part | Meaning |
|---|---|
| **Timestamp** | Physical time of allocation, in milliseconds. |
| **Classifier** | The entity's base type, as the catalog numbers it. |
| **Generator** | The unique id of the daemon that allocated it (in practice, of the runtime instance and daemon). |
| **Sequence** | A counter local to the generator. |

- **Globally unique without coordination.** Generators are unique, and a generator never issues the same timestamp
  and sequence twice, across restarts too, including IDs handed to transactions that later aborted (§17 Q18).
- **Sortable.** The timestamp comes first, so IDs sort by allocation time across the whole database. Roughly:
  allocation is not commit, and generators' clocks differ by up to `max_offset`.
- **Small, and widened without rewriting.** IDs start at 96 bits and can be widened to 128 later. A 96-bit ID is the
  128-bit ID with its last 32 bits zero, so widening keeps every existing ID verbatim, only padded (layout below).
- **Order-preserving as big-endian bytes**, at either width, so the key encoding needs no transform. Padding at the
  end keeps the order: a 96-bit ID sorts exactly where its padded form does.

| Bits | 96-bit ID | Added by the 128-bit form |
|---|---|---|
| 0–47 | Timestamp: milliseconds since the Unix epoch (about 8,900 years) | |
| 48–63 | Classifier (65,536 entity types) | |
| 64–79 | Generator, low 16 bits | |
| 80–95 | Sequence, low 16 bits (65,536 per millisecond per generator) | |
| 96–111 | | Generator, high 16 bits |
| 112–127 | | Sequence, high 16 bits |

The two fields that can run out, generators and sequence, grow into the added bits. Zero there means exactly what the
96-bit ID meant, so a generator keeps issuing across the upgrade with no renumbering. A generator that uses up its
sequence within a millisecond borrows the next millisecond, as Snowflake does. In memory an `Id` is always two `long`s
holding the 128-bit form, so widening changes the stored and wire encodings (a format version, §9), never the type.
Until then, the last 32 bits must be zero and the encoding writes 12 bytes.
- **Typed.** The classifier says what an ID refers to without a lookup: a `Ref<Person>` holding a report's ID is
  refused, and an ID in a log, changefeed or audit record describes itself.
- **Known before commit.** A new entity's ID is allocated when it is written, not when it commits, so one
  transaction can create a node and the edges to it. Aborts leave gaps; nothing depends on IDs being dense.
- **Hot spot.** Time-first keys put every new entity of a type at the end of its key range. On one node that is an
  append and cheap; split by key range it would be a write hot spot, so placement spreads new units of types with
  heavy insert rates by hash, or groups them under a parent in a hierarchy (§11.1).

---

## 4. Graph model

A node and an edge are physically the same thing, an entity stored as a row, and logically different. What makes a
row an edge is the role its references play in a graph, not how it is stored.

### 4.1 Nodes and edges

- **A node is an entity.** Any entity type can be a node type. Its fields are the node's properties; its label
  defaults to the type name.
- **A reference is a many-to-one edge, mapped by the node's ID.** An entity's `Ref<T>` field (a foreign key) is an
  edge from that entity to the one it names. Node and edge are the same row with the same ID: on the graph, a node
  with a one-way arrow. The edge has no identity or properties of its own beyond its node's.
- **An edge entity is a many-to-many edge, mapped by the edge's own ID.** It is a join entity whose type declares two
  of its references as source and target. Each row is one edge with its own ID, so it has properties, a vector set
  (§5), permissions and history like any entity. Parallel edges between the same pair are separate entities.
- **An edge entity is also a node.** Another edge can point at it, so statements about relationships ("Bob disputes
  *Ada authored report 7*") need no extra mechanism.

```java
@Entity record Person(String name, Ref<Team> team) {}        // node; team is a many-to-one edge
@Entity record Report(String title) {}                       // node
@Edge   record Authored(@Source Ref<Person> author,          // many-to-many edge: its own ID,
                        @Target Ref<Report> report,          // properties and vectors
                        Instant at) {}
```

(Indicative.) A **graph** is a named, compile-time declaration of node types and edge types, references and edge
entities alike. An entity can be in any number of graphs. Declaring a graph creates **adjacency indexes** (out-edges
and in-edges per node, by edge type) where storage does not already provide them: a reference's out-edge is the field
itself, so only its in-edges need an index. They are ordinary indexes, maintained in the writing transaction, so the
graph can never be out of step with the rows.

### 4.2 Deletes are reference rules

Every edge is made of references, so what deleting a node does to its edges is each reference's declared `on delete`
rule: `RESTRICT` (default: the delete fails), `CASCADE` (the referring entity, an edge entity for example, is deleted
too) or `SET NULL` (for an optional reference). There is no separate graph cascade rule. Updating a reference moves
the edge in the adjacency indexes in the same transaction.

### 4.3 Co-locating edges with their source

An edge entity type can declare its source as its parent (§3.3). Its storage key then begins with the source's, so a
node's out-edges of that type are one range scan with no index, and live on the source's shard; only in-edges need an
index. The cost is the hierarchy's: lookup by the edge's ID alone goes through the ID index, and changing the source
is a delete and re-insert. Without the declaration an edge entity is stored by its ID and indexed both ways.

### 4.4 Traversal and security

Every hop of a traversal is a row access and is checked against row-level security (§12.2). An edge whose far node
the user cannot see is treated as absent, never followed. Traversals that cross shards are possible but cost a
network round trip per hop. §11.2 covers co-location to avoid that.

**As built in M6** ([slice-M6-auth.md](plans/slice-M6-auth.md), W2 and W3): a follow, hop or fetch reads through the
same filtered reads as a scan, so a row the role may not see is absent at every step, with no path of its own. A hop
needs `SELECT` on each reference or edge column it goes by, and a fetched far node on its every column. A subtree
needs the role to see each table on the path it is found by. A checker compares every hop and follow, under random
policies and roles, with an oracle, and the graph suites run again as a role under a policy on every table.

---

## 5. Vector model

### 5.1 Vector sets

Every entity has a **set of vectors**, empty by default. Each vector in the set has:

- an **embedding key**, naming the embedding space it lives in (§5.5) and so its element type and dimension count.
  An entity holds at most one vector per key;
- an optional **instruction**: the task prefix an instruction-tuned model was given when computing it ("Represent
  this document for retrieval"). It is one of the vector's inputs, so changing it makes the vector stale, like a
  change to its source fields (§5.5);
- the raw vector *v*, stored denormalised, exactly as written;
- its **coefficient** *c* = 1/‖*v*‖, computed by the engine on every write, so *c*·*v* is the unit vector. A zero
  vector stores *c* = 0 and is excluded from cosine scoring.

Further:

- **Element types (MVP):** `float32`, `float16`, `int8`. `binary` (1 bit per dimension) later. An `int8` vector also
  carries its quantisation scale, and its coefficient is computed from the dequantised values, so scoring modes mean
  the same thing for every element type.
- **Vectors are rows, children of their entity** (§3.3): the storage key is the entity's, then the embedding key.
  Loading an entity's vectors is one range scan, they live on its shard, and deleting the entity deletes them.
  Which embedding keys an entity type may hold is declared with the embedding spaces (§5.5), not as columns.
- **Chunks are entities.** A long document does not get many vectors under one key. Its chunks are entities of their
  own, children of the document (§3.3), each with its own vector set, and the index is over the chunks.

### 5.2 Scoring modes

The query chooses how length counts. The executor derives every mode from the same stored data:

| Mode | Formula | Behaviour |
|---|---|---|
| `dot` | *a*·*b* | Direction **and** length: a longer vector in the same direction scores higher. |
| `cosine` | (*a*·*b*)·*cₐ*·*c_b* | Direction only: length ignored. |
| `l2` | ‖*a* − *b*‖ | Euclidean distance. |
| `l2_unit` | ‖*cₐa* − *c_bb*‖ | Distance between directions. Ranks identically to `cosine`. |

### 5.3 Indexes

A vector index covers one embedding key, over every entity that holds a vector under it.

- **Flat (exact):** a scan with SIMD-friendly loops. Always available, and the correctness baseline for tests.
- **HNSW (approximate):** built for **one declared metric**. A query in a different mode either uses the index with
  over-fetch and exact re-scoring, or falls back to flat. `EXPLAIN` and the audit record say which happened.
  Several HNSW indexes with different metrics may exist on one column.
- **`dot` over HNSW:** inner-product search is a weak case for graph indexes. An index declared for `dot` uses the
  standard augmentation (an extra dimension derived from the maximum norm) to turn it into nearest-neighbour search.
- **Filtered search:** a `WHERE` clause or row-level security must not quietly shrink results below *k*. The planner
  chooses pre-filtering (for selective filters) or filtered HNSW traversal with adaptive over-fetch.
- **SIMD:** the JDK Vector API is attractive but must be checked under native-image. A scalar fallback is required
  regardless, as the reference implementation. Hand-written kernels (assembly behind Panama, as tactroller binds
  native code) are allowed only in an optional module, called per block of vectors, never per pair.
- **Determinism:** SIMD reorders floating-point additions, so different kernels (AVX2, AVX-512, NEON, scalar) give
  different low bits, and near-ties in a top *k* can order differently on different shards or replicas. Integer
  accumulation (`int8` vectors, exact in any order) or a fixed reduction order must be decided before kernels are
  written (§17 Q13).

**As built in M6** (W3, W6): a role's visibility joins the filter a vector search gives the index, so filtered HNSW
collects only entities the role sees and returns *k* when *k* are visible; the flat paths read through the filtered
reads. The planner does not cost a policy's selectivity, since the filter at the index already keeps *k*. Recall against
brute force over the visible rows, with a policy leaving a half, a tenth and a hundredth of 2,000 chunks, was 200 of
200 at each (the bar is 95%). A space's vector row is seen exactly when its entity's row is.

### 5.4 Embeddings address entities; keys identify them

A knowledge base is entities as rows, connected as graph nodes and edges, and found by embedding. An entity's
embeddings are its vector set (§5.1). Re-embedding with a new model adds a vector under a new embedding key beside
the old one (§5.5).

**The entity ID stays the identity.** Embeddings move when the model changes and are not unique, so an identity
built on them would break every edge that points at it. Embeddings are how entities are *addressed*:

- **Entity resolution:** a new mention is matched to its nearest existing entity; above a cosine threshold it links
  to it, below it becomes a new entity. The coefficient (§5.1) is what makes the threshold length-independent while
  `dot` ranking stays available.
- **Traversal steered by meaning:** start at the entities nearest a query, follow edges, and rank neighbours by
  similarity at each hop. This is one query in one transaction model, not a vector store and a graph database
  joined by hand.
- **Edges carry embeddings too:** an edge entity (§4.1) has its own vector set, so relationships are searchable by
  meaning as well as entities. A reference edge shares its node's.

Updating a fact, its edges and its embedding is one commit, so text and vector never disagree. That holds for every
*synchronous* embedding version; §5.5 covers versions filled in afterwards.

### 5.5 Embedding versions and upgrades

A semantic index has **several embedding versions live at once**, and a new one is filled **asynchronously** while the
others keep serving.

- **A version is an embedding space:** model, model version, element type, dimension count and any preprocessing,
  under an **embedding key** (`doc@v2`). Its vectors are the entries under that key in each entity's vector set
  (§5.1), with their own indexes. Vectors from different spaces are not comparable, so the space is part of the type:
  a query names one version (or gets the default), its query vector carries that version's key, and a mismatch is
  refused.
- **Declared sources.** A version declares the entity types it applies to and the fields it is computed from. A change
  to a source field, or to the vector's instruction, makes that entity's vector in that version **stale**. Each vector
  records a digest of the sources and the instruction it was computed from, so an edit to another field leaves it
  current. Deriving the sources from the code instead of declaring them is close to `vexelray-runtime`'s Q21.
- **Synchronous or asynchronous, per version,** for good. A synchronous version must be supplied in the writing
  transaction, which fails without it; §5.4's "one commit" guarantee is about these. An asynchronous version is filled
  by an **embedder**: a client that asks the engine for work, computes vectors and writes them back as streamed
  micro-commits (§7.2). The engine runs no models (§17 Q15).
- **The engine hands out the work.** It tracks, in memory and from the rows, which entities lack a current vector. It
  gives them out with their source fields and a token, leased for a time so that several embedders share the work.
  Backfill, catching up and restarting are one path. An embedder does not tail the changefeed, which reaches back only
  its window (§11.4), too short for a backfill.
- **Stale writes are refused.** A vector is its own row (§5.1), so an edit to the entity and a vector write do not
  collide as writes. Instead an embedder's write is conditional on its token, a digest of the sources it was given.
  The server compares it with the entity's sources at its own snapshot, and guards the entity's row against an edit
  after that, so the commit protocol needs nothing new. If the sources changed, the outcome is `Stale` (or `Conflict`,
  for an edit after the check) and the entity is handed out again. A vector never lands on text it was not computed
  from (`vector_matches`, §16.1), and model inference need not fit inside X.
- **Coverage.** Each asynchronous version has a **coverage watermark** *C*: an entity without its current vector had its
  sources written, or its vector removed, after *C*. It is separate from the index's applied watermark (§10), which
  says only that the log has been applied. A search answers at once, stale vectors included, and its audit record gives
  the coverage and how many results are stale. A transaction may instead ask, as it begins, to wait until everything
  committed before the call is covered. The wait comes *before* the snapshot is taken: a vector commits after the edit
  it is computed from, so a read at *T* never sees it, however long it waits (`late_vector_unseen`). (§17 Q16.)
- **Life cycle:** `building` → `active` → `default` → `retired` → dropped. An asynchronous version may become `active`
  once its coverage has reached its creation, which means the backfill is done. Making a version the default is one
  catalog commit at a timestamp, so every query before it sees the old default and every query after sees the new one.
  A retired version is dropped by hand; nothing drops it automatically.
- **Per-version settings.** Thresholds such as entity resolution's (§5.4) and HNSW parameters are set per version,
  because similarity distributions differ between models. The audit (§11.5) records the version every vector query
  used.
- **Cost.** Each live version stores its own vectors and indexes, so an upgrade temporarily needs the storage of both.
  The backfill is bounded by how many vectors are out for work or being written, not by a lower rank: an embedder's
  commit writes only the vector's row, so it can cost a foreground commit nothing but the deletion of that entity or
  an `embed` of its own.

**As built in slice 6** ([slice-6-priority-and-embedders.md](plans/slice-6-priority-and-embedders.md) §6.4 to §6.10,
ruled 2026-12-21, built 2026-12-22):

- **In the engine:** the tracker (`Coverage`, one per version) runs in a step and a daemon of its own. `Engine.take` and
  `Engine.coverage` ask it, `Write.embed` carries a vector and its token, and `TxnOptions.covering` waits. Over a link
  the wait holds no thread of the server's. A role needs only `EMBED`, not `UPDATE` (§12.2).
- **In the client:** `Embedder` is an object with a `step`, given the application's model and driven by the
  application. It owns no thread, and works on any `Engine`, in process or over a link.
- **Limits,** by default: 100,000 entities remembered as pending for each version (`knowledge.embed.pending`), past
  which it scans the tables again; a lease of 60 s (`knowledge.embed.lease`); 256 vectors in flight
  (`knowledge.embed.inflight`).
- **After a restart** the tracker reads every entity of each asynchronous version again. Until it is done, coverage
  starts from nothing and a transaction that asked for it waits.
- **One text the model always refuses holds coverage back for good.** The `Embedder` reports it to the application,
  which must embed it itself or change it.
- **Measured** (Windows, 768 dimensions, a model that costs nothing, 192 MiB of rows flushed, medians): 17,369 vectors/s
  in process, 14,442 through the client over in-VM and 10,976 over loopback TCP. An edit is covered about 4 ms after its
  acknowledgement. No bound is set.
- **Shown by:** a populated table upgraded from one version to the next under steady writes, its embedder killed and
  restarted midway; random edits, deletes and reverts raced against embedders, every vector checked against the
  history; coverage checked against a reading of every row; and the same natively, against the server binary.

---

## 6. Time, versions and conflicts

### 6.1 Versions

Storage is multi-version. A write creates a new version stamped with the transaction's **commit timestamp**; it never
overwrites in place. A reader at snapshot *S* sees, for each row, the newest version with timestamp ≤ *S*.

### 6.2 Clocks and trust

- Every node runs a **hybrid logical clock**. Nodes bound their mutual offset by a configured maximum (`max_offset`).
  A node whose offset exceeds it stops serving rather than risk misordering.
- A connected client keeps a clock **synchronised with its gateway** (offset and round-trip estimate, refreshed
  continuously over the session).
- **Trusted clients** (privilege `TRUSTED_CLOCK`) stamp their own snapshot and propose their commit timestamps. A
  snapshot is honoured inside `[now − X, now + max_offset]`; outside it, the transaction is refused.
- **A trusted commit stamp can only move a commit later, never earlier.** Every commit timestamp is above the node's
  clock, so the log stays in timestamp order. Honouring a stamp below the clock breaks that order and can hide an
  acknowledged write beneath an older version (proved by counterexample, §16.1).
- **For ranking, a proposed stamp counts as `max(stamp, now − δ)`**, with δ about `max_offset` (§17 Q2). Without the
  clamp, a trusted client stamping `now − X` outranks every commit of the last X however well its clock is
  synchronised; with it, the advantage is at most δ. An honest stamp gains no more than its synchronisation error.
- **Untrusted clients** get server-assigned timestamps. They cannot gain precedence by stamping the past.
- A client timestamp is a **lower bound, never a rewrite of history.** If a commit's timestamp is at or below a read
  the server has already served on the same rows, the commit timestamp is pushed above that read (a *timestamp cache*
  per shard). Readers never see the past change under them.
- **A read at T waits for the commits in flight that write what it reads, not only for the clock.** A batch can be
  stamped and still waiting for its log force, so a read served at T once the clock passes T could miss it and then
  see it appear beneath. A read at T is served only when every commit stamped at or below T that writes a key it
  covers has been applied. Commits that write nothing it covers cannot change what it sees, so it does not wait for
  their force (`canServe`, §16.1). A read served says nothing of another item at T (`served_is_for_its_item`), so
  whatever reads without naming keys waits for the **applied watermark**: everything stamped at or below T applied.
  This holds on a single node, not only for remote indexes (§11.3), which wait for their watermark.
- **Leading commit stamps (§11.1.1) are not HLC observations.** They are more than `max_offset` ahead of the
  physical clock on purpose, so the rule above would refuse them (proved, §16.1). They are marked as future stamps,
  like CockroachDB's synthetic timestamps: they neither advance a node's HLC nor are checked against `max_offset`.

### 6.3 The deadline rule

A normal write transaction must arrive at the server, ready to commit, before **snapshot + X**.

- The **client** predicts arrival from the synchronised clock and measured latency, and **aborts locally** if it
  cannot make the deadline. Long write transactions never reach the server.
- The **server** enforces the same rule, because clients can be buggy or untrusted.
- Consequences: no write transaction starves (none lives long enough to), and versions older than about
  `now − max(X, R)` can be garbage-collected promptly. Postgres's classic problem of one long transaction blocking
  cleanup cannot happen on the normal write path.

Work that cannot fit in X uses one of the other write paths (§7). A priority transaction is exempt while it holds
claims, and only then (§7.3).

**As built** (checked 2026-12-22, slice 6 W7), two parts of this are not there:

- **The client does not abort locally.** Its clock is not synchronised with the server's (§6.2), so it predicts
  nothing. The server refuses a late commit (`DeadlineExceeded`), which is what safety needs; the client learns so only
  then.
- **An open transaction holds back cleanup for as long as it is open,** past X too. The horizon is the oldest open
  snapshot, and nothing ends a normal transaction whose deadline has passed. A client gone abandons its session's, but
  one that a live client forgets, or that runs in process, stays. §17 Q33.

### 6.4 Conflict detection and ranking

Writes are optimistic: a transaction buffers its writes and sends them with its commit. At commit, the row's shard
leader checks each written row for a version committed after the transaction's snapshot.

1. **A committed version always wins.** If a conflicting commit is already durable, the arriving transaction loses.
   Acknowledged commits are never revoked.
2. **Among commits pending in the same validation batch** (group commit), the winner is chosen by rank:
   1. a priority transaction (§7.3) over anyone else;
   2. newer snapshot over older (rewards short transactions);
   3. earlier commit timestamp over later;
   4. trusted client over untrusted;
   5. lowest transaction id, as a deterministic final tiebreak.
3. **The loser aborts** with a conflict error naming the rows involved. Retrying is the client's job. The design lets
   the engine retry by itself when the whole transaction is a single statement it can run again; that is not built.
4. **A claimed row is refused before any of this.** A commit that writes a row a priority transaction has claimed ends
   `Claimed`, not in conflict, whatever its rank (§7.3). Rule 1 is unchanged: a claim stops commits not yet decided,
   and never undoes one.

**What is checked is more than what is written.** A commit also carries **guards**: rows and ranges it relies on, such
as the rows its references name, refused as conflicts like its writes (§16.1). The check asks only whether each was
written *after the snapshot*, so data flushed to files before it is not read (slice 6 §6.11).

**Progress is for the system, not each client.** The deadline bounds how long a transaction lives, not how often
its client must retry. A client whose transactions take longer from snapshot to arrival than a competitor's can lose
every round, for any X ≥ 2 ticks (proved, §16.1). Ranking can't fix this, because a competitor in an earlier batch wins
by rule 1 whatever the rank. The proposed fix is escalation: after a few conflicts, a retry first claims its write
set, like a priority transaction (§7.3) but bounded by X. The claims exist; escalation is not built (§17 Q14).

### 6.5 Isolation levels

Chosen **per transaction**.

| Level | Guarantee | Cost |
|---|---|---|
| `READ UNCOMMITTED` | May read another transaction's pending writes. | Cheapest. Sees writes that may roll back. |
| `READ COMMITTED` | Each statement reads at its own, fresh snapshot. | Repeated reads in one transaction may differ. |
| `SNAPSHOT` **(default)** | The whole transaction reads at one snapshot; write-write conflicts are detected (§6.4). | Permits *write skew*. |
| `SERIALIZABLE` | Equivalent to some one-at-a-time order. | Also tracks reads and aborts dangerous read-write cycles (as in Postgres SSI). More aborts. |

Read tracking (the record of which rows and ranges a transaction read) is part of the transaction structure from M2,
even though `SERIALIZABLE` lands later, so adding it is not a redesign.

**As built:** `SNAPSHOT` and `READ COMMITTED`. The MVP closes without the other two, which have no slice (slice 6,
P-1).

---

## 7. Write paths

| Path | Atomicity | Bounded by X? | Typical use |
|---|---|---|---|
| **Normal transaction** | Whole transaction | Yes | Interactive operations, OLTP |
| **Streamed micro-commits** | Each commit | Yes, per commit | Bulk loads, sync-heavy apps |
| **Priority transaction** | Whole transaction | No | Admin batches, migrations |
| **Read-only snapshot** | n/a (consistent at one timestamp) | No, bounded by R | Analytics, map-reduce |

### 7.1 Normal transaction

§6 in full. Commit mode is chosen per commit (§8).

### 7.2 Streamed micro-commits ("fast progressive commit")

A bidirectional stream on one session:

- **Inbound to the client:** a **changefeed** of committed changes for the tables or query the client subscribed to,
  in timestamp order, interleaved with watermarks. The client's working copy stays current, which minimises conflicts.
- **Outbound to the server:** a pipelined sequence of small, independent commits. The client does not wait for each
  acknowledgement before sending the next. The server can fold many into one log flush.
- **Idempotency:** every commit carries a client-generated **idempotency key**. Resending a commit whose outcome is
  unknown (for example after a dropped connection) is always safe; duplicates are discarded and answered with the
  original outcome. Keys are retained for a configurable window.
- **Responsibility:** each commit is atomic; the batch as a whole is not. The application owns retries, partial
  progress and error handling, with each commit's outcome delivered on the stream.

**As built in slice 5** (2026-12-07 and 2026-12-08; [slice-5-server.md](plans/slice-5-server.md) §10, W4 and W5):

- **One interface, in process and over a link.** `Engine.stream()` answers a `CommitStream`.
  `send(snapshot, writes, options)` carries a whole write set (`Write`: a row put under its ID, or a delete) and
  answers the future of its outcome. Reads are not part of it: a commit that needs them is a transaction.
- **Its snapshot** is normally the position of the client's feed. The server takes it as given if it is at or below
  the applied watermark and no further back than X. Otherwise it is refused. It needs no trust, since any transaction
  could read there.
- **In flight:** at most `knowledge.stream.inflight` (1,000) micro-commits per session without an outcome (§17 Q8).
  The client holds itself to the limit, and `send` waits for one to end.
- **New IDs** come from the session's blocks (§17 Q18), so a stream needs no round trip to name a new row.
- **A link that drops** is resumed, as below. If the session itself is lost, each micro-commit still without an outcome
  is sent again, whole and under its key. The server applies it once, whichever copy the sequencer decides first, and a
  resend answered as a duplicate gives the caller the first outcome.
- **Throughput,** 10,000 one-row commits, default settings on a real directory, four runs on Windows:

  | | Commits/s |
  |---|---|
  | 16 threads in process, a transaction of one insert each | 5,700 to 10,600 |
  | One stream in process | 22,000 to 31,000 |
  | One stream through the client over in-VM | 9,200 to 17,700 |
  | One stream through the client over loopback TCP | 10,400 to 15,200 |

  Bounded (slice 5, C-16, at twice the measured numbers): every round through the client at least 4,600 commits/s
  over in-VM and 5,200 over TCP. A client's stream runs at about half an in-process one. The difference is the one `Sessions` thread, which
  decodes, checks and applies every micro-commit.

  Slice 6 found and fixed two causes of slowness: a read that waited for commits it had nothing to do with (§6.2; slice
  6 §6.9), and a scan of the catalog on every call once data was flushed (slice 6 §6.11). Since the first, the same
  measure gives 64,000 to 76,000 in process, 35,000 to 49,000 over in-VM and 15,000 to 18,000 over TCP. C-16's bounds
  are unchanged, and far below that.

### 7.3 Priority transaction

For work that must be atomic but cannot fit in X. A holder of the `COMMIT_PRIORITY` privilege asks for one; holding it
does not raise a role's normal commits in rank. It is **pessimistic**, so nothing already acknowledged is ever revoked:

- **It claims as it begins:** rows, whole tables or subtrees, all granted or none. Its snapshot is taken after the
  grant, so no earlier commit can conflict with them. A later write outside its claims claims its row when it is made,
  and is refused there if the row has changed since the snapshot.
- **It also holds what it relies on:** rows its references name, references to a row it deletes, unique values and its
  tables' definitions. Without holds, another commit could still make it fail (`unheld_guard_loses`, §16.1).
- **Others are refused at once.** A normal write to a claimed row ends `Claimed`, at the write call or as the commit's
  outcome, instead of losing later in conflict. Reads are never refused.
- **The first to claim wins,** among priority transactions too, whatever their rank. Ranking decides only between claims
  in one batch. Nothing waits for a claim, so nothing can deadlock.
- **It is exempt from X only while it holds claims.** Once it has committed or been ended, a commit of its that arrives
  late or again is refused at its deadline like any other. While open it holds back version cleanup.
- **A budget** stops one from freezing the engine: how many rows it claims, how much it writes, how many are open at
  once, and how long each may stay open. One that goes over its rows, its writes or its age is ended; one too many is
  refused as it begins.

**As built in slice 6** ([slice-6-priority-and-embedders.md](plans/slice-6-priority-and-embedders.md) §6.1 to §6.3 and
§6.8, ruled and built 2026-12-21), in process and over a link:

- **How it is asked for:** `TxnOptions.withPriority(Claim.rows(…), Claim.table(…), Claim.subtree(…))`, at `SNAPSHOT`
  isolation, not at a snapshot of its own choosing and not on a stream of micro-commits. Claiming a table needs a grant
  to write it. A claim of rows or of a table leaves out their extensions and vectors; one of a subtree includes them.
- **The budget,** by default: 100,000 rows (`knowledge.priority.rows`, where a table or subtree counts the rows in it),
  16 MiB of writes (one log record, as for any commit), 4 open at once (`knowledge.priority.max`) and an hour
  (`knowledge.priority.age`). 16 MiB is little for a migration: 100,000 rows of more than about 160 bytes do not fit.
- **What ends one:** its commit, its close, its age, its budget, its session's end, or an admin (`Security.endPriority`).
  `Security.priorities()` shows an admin the open ones, with role, age, snapshot, rows and bytes, and whether the client
  is away. Each one's beginning
  and end is recorded in `$audit`. A crash ends them all, since claims are only in memory.
- **What it costs others:** nothing measurable without claims. A lone commit takes 1.00 of what it did before, and
  10,000 micro-commits 0.96. A write that needs a claim of its own takes about 1.5 ms, against 0.05 ms over a link when
  its table is claimed first, so a migration should claim what it will write as it begins.
- **Shown by:** three at a time open longer than 3 × X beside 16 writers, with no anomaly; each kind of hold shown
  needed by taking it out; every way of ending; a link cut while one begins, writes, is idle and commits; and one from
  the native client against the native server.

### 7.4 Read-only snapshot

Reads at a fixed timestamp, never conflicts, and may run on any copy whose watermark has reached it. Old versions
are retained for **R**, with a hard cap; a query older than that fails with a "snapshot too old" error.

**As built:** old versions are kept for R, and for as long as an open transaction can read them. There is no cap and no
"snapshot too old": a transaction reads its snapshot until it is closed, and holds back cleanup meanwhile (§6.3,
§17 Q33).

---

## 8. Commit modes and session guarantees

- **Synchronous commit:** the call returns once the commit is durable on a quorum of the shard's replicas. Slow,
  certain.
- **Asynchronous commit:** the call returns at once with a **commit future**. The future resolves later with success,
  conflict, deadline or constraint failure. Async gives up waiting, not consistency: a commit that fails is reported,
  never silently lost.
- **Read-your-writes:** the session remembers the timestamp of its latest commit. Its next read, on any node, waits
  until that node's watermark covers it. A client never sees its own write disappear, even with async commits on a
  distributed cluster.
- **Durability levels (a default per database, overridable per placement unit, §11.1):** local log flush, quorum
  flush (default for sync). Durability is separate from how fresh copies' reads are (§11.1.1).

**As built in slice 5,** on one node ([slice-5-server.md](plans/slice-5-server.md) §10, W2 to W5):

- **Read-your-writes** is the client's floor: the highest commit timestamp it has seen, from its commits, its schema
  changes and its feeds. It is sent with each `begin`, and the server refuses a snapshot below it. A transaction
  begun at a trusted snapshot carries none. Proved in the model (`read_your_writes`, `Feed.lean`), so M8's copies
  keep it.
- **A dropped link does not end a session** (slice 7, N-10, W6). The server keeps it for 30 s
  (`knowledge.session.resume`), with its open transactions, claims and cursors. The client reconnects, logs in as the
  same role, names its session and is given it back. It sends again every request without an answer, in order and under
  its number. The server does those it had not heard, and repeats its reply to the others, which it keeps until the
  client says they came. So nothing is done twice, and a call only waits. A client that closes ends its session at once.
- **An outcome lost with its session** (slice 5, C-6): the server was restarted, another leads, or the client was away
  for too long. Every commit through the client carries an idempotency key: the
  caller's, or one the client makes. An interactive transaction lived in the session the link was, so its commit
  cannot be sent again. The client asks the server to settle its key instead: the sequencer answers with the first
  outcome if the key was decided, and otherwise records the key as not applied, so a copy still on its way applies
  nothing. Either way the commit applies at most once and the caller learns which. The commit protocol is unchanged.
  A commit sent longer ago than the key window (5 min) fails as unknown.
- **A transaction or cursor of a lost session** fails with `SessionLost`: nothing of it was applied.
- **`Engine.run(options, work)`** runs a transaction and commits it, and begins again after a conflict, a lost session, a
  lost leader or a deadline, for 60 s by default. It never runs one again that may have committed: it settles the key
  first (`Engine.settle`), and throws `OutcomeUnknown` if nobody can say. An embedded engine has it too.
- **A link that dies silently** is noticed after 30 s, by both ends. A normal transaction must commit a write within 30 s
  of its snapshot (δ, §6.3), so it is then too late, and `run` begins it again. A priority one goes on.

**Decided for slice 7, not built** (2026-12-22; [slice-7-replication.md](plans/slice-7-replication.md) §4):

- **One durability level:** a commit is acknowledged when a majority of its shard's replicas have forced it to disk
  (N-6). A single node is a majority of one, so nothing changes there.
- **A follower's read is asked for:** `TxnOptions.stale(within)`, read-only, still at or above the client's floor
  (N-12). Everything else goes to the leader.

**Built so far** (slice 7, W8): a cluster of servers runs, one replica of the shard in each, formed and repaired by the
server's own program while stopped ([building.md](building.md)). They elect, take over and copy their stores, over links
of their own on which each side proves a shared key. The log says what every wait and failover was due to, and
`Engine.replicas()` lists them.

- **Only the leader's port for clients is open,** so whatever finds the port that accepts finds the leader: a client given
  every address, which tries them in turn, or a plain TCP proxy ([configurations](building.md)). Neither costs more than
  the 5 s that a failover may take.
- **A lost leader costs a pause of 2.5 to 4.1 s,** measured over ten kills with the defaults on one machine. Most of it is
  waiting out the old leader's lease.
- **An `ADMIN` can hand the lead over** before a planned restart (`Replicas.handOver`), which is recorded in `$audit`. The
  new leader still waits out the old one's lease.

A shard commits through the replication core. The sequencer sends a batch and goes on, with up to 8 out
(`knowledge.replica.batches`), each decided against those before it. An answer of any kind waits for every batch sent
before it. Work that needs a leader fails as `NotLeader` where there is none, which says whether a commit is in doubt.

---

## 9. Storage engine (per shard)

- **Write-ahead log:** the single ordered record of commits for a shard, and the unit of replication. It is in
  timestamp order, within each unit when the shard's units have different leads (§11.1.1).
- **What a log record says** (log format 2, slice 7): its index in the shard's log and the term of the leader that wrote
  it, then a commit or a leader's lease. A replica whose last records a new leader has others for writes those in a new
  segment, which replaces them from its first index on. Nothing written is ever changed. Format 1 still reads.
- **Version store:** log-structured, an in-memory sorted buffer that flushes to immutable sorted segment files,
  merged in the background. Keys are `(table, row key, commit timestamp descending)`, which makes "newest version at
  or below *S*" one seek. A segment records its newest timestamp and a Bloom filter for each block, so a read skips
  those that cannot answer it. Version GC happens during merges, using the horizon from §6.3 and §7.4.
- **Secondary and graph indexes:** the same structure, keyed by index key plus the row's key, versioned like rows.
- **Vector indexes:** their own files (HNSW layers, quantised blocks) with a per-index log position, rebuilt or
  caught up from the log after a crash.
- **Page and file format:** versioned from the first release; every file carries a format version and checksum.
- **Record encoding:** log records and segment metadata are candidates for intrabuf, sharing schemas with the wire
  where they describe the same thing (a row change is the same record in the log, in replication and in a
  changefeed). Intrabuf's default promise is only that the same build reads what it wrote, so every on-disk schema
  must declare an explicit compatibility mode: a new build must read files and logs written by older ones.
  Row payloads themselves stay in the engine's own column layout, since table schemas are user-defined at runtime,
  not compile-time records. Slice 1 uses a hand-written, versioned format for the log and segments and leaves this
  open (§17 Q9).

---

## 10. Index plugin interface

All index kinds (B-tree, graph adjacency, vector, and future ones such as full-text) implement one SPI:

- `apply(change, commitTs)`: apply one committed row change.
- `scan(predicate, snapshot)` → entity IDs plus optional scores.
- `cost(predicate)`: estimate for the planner.
- `watermark()`: highest timestamp fully applied.
- `rebuild(source)`: rebuild from the row store.

An index is maintained in one of two ways, decided by placement, not by its kind:

- **Local:** on the same node as its rows, updated inside the writing transaction.
- **Remote:** on an index node (vertical distribution), fed by the shard's change stream and serving reads only at
  timestamps its watermark has reached (§11.3).

Plugins are never discovered reflectively. Under `vexelray-runtime` the registry is `All<IndexPlugin>`, contributed
by starters and generated by its processor (built in slice R: `ShardStarter` provides the B-tree, and the list fills
`ShardSettings.indexes`). Without the runtime, as in the testkit, it is the explicit list `IndexPlugins.builtIn()`.

---

## 11. Distribution

### 11.0 Runtimes and daemons

The engine is **a network of portable daemons**. Every long-lived part (shard leader, log writer, index applier,
changefeed pump, gateway router, clock sync) is a `@Daemon` from `vexelray-runtime`, fixed at compile time. Daemons are
grouped into a few **runtime kinds**, each a compiled set of daemons. The runtime side of this (daemons, lifecycle
hooks, portability rules, spawning) is specified in `vexelray-runtime`'s `docs/plans/clean-slate.md` §2.4 to §2.7.

| Runtime kind | Daemons (indicative) |
|---|---|
| **Gateway** | Planner and router, scatter-gather, auth, clock sync, audit. Its listener is a `@Source`/`@Destination` per client connection. From M9, when there is more than one shard to route to. Until then a client's session lives in the shard-replica runtime (slice 5, C-2). |
| **Shard replica** | Log writer, Raft, conflict validation and ranking, version store, local indexes, changefeed. A provider opens the shard and replays its log before any daemon is built, so a failed recovery is a failed start; the runtime closes it after its daemons stop (slice R, R-8). |
| **Index node** | Log consumer, remote index applier, watermark, query serving. |
| **Server** | Spawns and watches the other runtimes on a machine (`knowledge-server`); placement. |

- **Libraries own no threads.** The engine's logic (storage, transactions, indexes) is plain libraries whose
  long-running work is step-driven objects. A daemon hosts them; in tests a driver thread does. That is what lets
  slice 1 be built before the runtime is ready.

- **Multiplicity comes from runtimes, not instances.** A machine holding eight shard replicas runs eight shard-replica
  runtimes. A runtime spawns another runtime and connects to it over elektro-Q: the in-VM transport when they share a
  process, uds or tcp across processes and machines.
- **Embedded mode** is the server runtime launched in the host application's JVM, which spawns the others there, all
  linked over the in-VM transport. A cluster is the same runtimes spread out. No daemon's code differs between the
  two.
- **Portable means correct over the wire.** Every message is an intrabuf record (§13); every ask has a deadline;
  every state change carries an idempotency key; a daemon assumes its peer can vanish. What a daemon receives by
  injection is either portable or declared local to its runtime (the storage files, the clock), and the processor
  enforces the split.
- **Granularity follows from it.** Each daemon is a thread, so a shard is a coarse unit (tens per machine, not
  thousands). Finer key ranges inside a shard are data handled by that shard's daemons, never more daemons.
- **Tooling:** ottermate and the Inspector attach to any runtime by its diagnostics link, and through discovery to the
  whole network.

**As built in slice R** (2026-12-06; [slice-R-runtime.md](plans/slice-R-runtime.md) §10 has the detail):

- **The shard replica's daemons are its steps.** The shard's five steps (sequencer, flusher, compactor, builder,
  vectors) each run on a daemon of `knowledge-shard-runtime`. A daemon is parked until work queued for its step wakes
  it (a `Wake` state keyed by step, sent by the libraries through `Wakeup`), so an idle shard calls no step. A step
  that reports more work wakes its daemon again for the next frame instead of looping. The compactor and the vector
  step also tick on the runtime's `Timer` (every 10 s), because their horizon and checkpoint age move with time, not
  with writes. The five daemons share one `Shard`, as the testkit's driver threads do, and go on sharing it in M8, since
  replication is between runtimes (slice 7, N-16). Slice 6 added a sixth, coverage.
- **The sequencer's frame is 100 µs**, measured on Windows against `LocalDriver` with every commit forced to the log:
  a lone commit's median 1.87–1.96 ms on daemons against 1.87–1.90 ms (at most 0.08 ms more), and a 16-thread storm
  at 92–120% of `LocalDriver`'s throughput. A 1 ms frame cost 0.13–0.32 ms a commit and up to a quarter of a storm.
- **A provider opens the shard,** and it replays the log before any daemon is built, so a failed recovery is a failed
  start: status 70, in the server too. The runtime closes the shard after its daemons stop. A `StatusDaemon` sends
  `ShardStatus` (`OPEN` with the recovered-to timestamp and generator, then `CLOSING`), the first engine message to
  cross a link.
- **One binary, two runtimes.** The server runtime (`knowledge-server`) spawns the shard-replica runtime
  (`knowledge-shard-replica`): as a child process over UDS with three restarts by default, or in its JVM with
  `spawn.shard.in=same`. Its `Supervisor` hears the shard's status and the link's state. The runtime compiles one
  entry per module, so each runtime entry is a module of its own.
- **Shown by:** the slice 1–4 suites running again on daemons through the runtime's `Runtimes` harness (104 tests,
  no anomaly); the acceptance binary (`knowledge-workload`) natively with empty reachability config, in both
  placements; and the kill test, which kills the child shard three times mid-workload, sees the server restart it and
  hear its status each time, and finds every acknowledged row.

**As built in slice 5** (2026-12-06 to 2026-12-17; [slice-5-server.md](plans/slice-5-server.md) §10 has the
detail):

- **Sessions live in the shard-replica runtime** (slice 5, C-2), where the `Engine` is. It declares an accept end,
  `clients`, at the setting `accept.clients.address` (`tcp:<host>:<port>`, `uds:<path>` or `local:<name>`). Given
  to the server, the setting reaches the shard it spawns. Each client that connects is a peer with a link of its own,
  and each link is one session. The runtime's accepted links (its Q23) were built for this.
  - The `Sessions` daemon hears every client's requests with the peer that sent them, holds each session's open
    transactions, cursors and ID blocks, and answers that peer alone. A commit is sent without holding its thread,
    and the outcome is sent when it is decided.
  - A `Feeds` daemon serves the changefeeds (§11.4).
  - Queries run on the runtime's job pool (`QueryJob`), handed the session's transaction on a `@Local` topic, so a
    long one holds up no other session (slice 5, G7, after the slice). Scans run on the `Sessions` thread a page at
    a time.
- **The client is a runtime of its own** (C-3), `knowledge-client`: one daemon holding a connect end to `clients`.
  `KnowledgeClient.connect(address)` launches it in the application's process, in the background, and answers a
  `ClientEngine`: the `Engine` and `Txn` interfaces, each call a request with a deadline and a wait for its reply.
  It keeps the schema's codecs, so entities are encoded and decoded in the client, and the server registers from
  definitions alone.
- **Embedded mode** is `knowledge-embedded`. `KnowledgeEmbedded.start(dir)` runs the production server runtime in
  the application's JVM with its shard in the same JVM (`spawn.shard.in=same`), listening at an in-VM address of its
  own, and one client connected there. Moving between embedded and remote is a change of that one call. Closing the
  engine closes the client, then the server, which closes the shard.
- **What a call costs** (slice 5, C-16), on Windows, each median over three rounds of 1,000:

  | | Point read | Lone commit |
  |---|---|---|
  | The engine in its own runtime | 0.001 ms | 1.79 to 1.91 ms |
  | Through the client over in-VM | 0.038 to 0.071 ms | 1.61 to 1.74 ms |
  | Through the client over loopback TCP | 0.067 to 0.077 ms | 1.63 to 1.73 ms |

  So a request costs about 0.04 ms over in-VM and 0.07 ms over loopback TCP. A commit is the log's force, and is no
  slower through the client. Streams are in §7.2. **Bounded** (C-16, ruled 2026-12-17, at twice the measured
  numbers): the tests hold each median through the client to twice the worst measured, a read to 0.142 ms over
  in-VM and 0.154 ms over TCP and a commit to 3.48 ms and 3.46 ms.
- **Shown by:**
  - the slice 1–4 suites a third time, each engine a client over in-VM, and three of them over TCP;
  - a link cut ten times at random points under interactive transactions and under streams, losing nothing;
  - the acceptance workload through an embedded engine;
  - natively, with empty reachability config, a client binary (`knowledge-client-workload`) running the workload
    against the server binary over UDS and TCP, and embedded;
  - the kill test with the writer in the client, killed three times against a server that stays up, which keeps every
    acknowledged commit.

### 11.1 Shards, ownership and copies

*Provisional (§17 Q7).* Partitioning and replication are one mechanism. A replica is a copy of all of a shard, a
partition is a shard with no copies, and in between are copies of part of a shard, so shards may overlap. Two knobs
set how closely a copy follows its owner. Placement starts from declarations and then follows use, and it is never
allowed to do worse than a single shard (§11.1.3).

- **A shard is one log with one sequencer, its owner.** It is a runtime (§11.0), and it holds placement units from
  any number of tables. A single-node deployment is one shard holding every unit, with no copies.
- **A placement unit is what is placed and moved:** a hierarchy subtree (§3.3), an entity with its parented edges
  (§4.3) and its vectors (§5.1), or a group of entities the placer has found are used together. A **placement
  directory**, a system table cached at gateways, maps units to shards. Time-first IDs (§3.4) do not keep related
  entities next to each other in the key space, so placement is by directory, not by key range alone.
- **Every key has exactly one owner at every timestamp. Ownership is a partition; copies are not.** The single
  sequencer per key is what the commit proofs rest on (log order, no lost updates, committed always wins, §16.1).
  Two owners for one key would be multi-master replication: conflict resolution across logs, and none of those
  proofs. Duplication is for reads only.
- **A copy is a log consumer filtered to a set of units.** A full Raft replica, a read copy of a few hot units on
  another shard's machine, and a remote index (§11.3) are the same mechanism with different filters. Every copy
  publishes a watermark and serves a read at *T* only once it has applied everything at or below *T* (§6.2). A
  copy serves a read only if every key it covers is in a unit it holds, closed at or above *T*. Its reads are then
  exact, and reads at one timestamp on different copies are parts of one snapshot, so a transaction may read
  different units from different copies (proved, §16.1).
- **Two knobs per unit, kept apart:**
  - **Durability:** how many copies must persist a commit before it is acknowledged (local flush, quorum; §8).
    This is fault tolerance.
  - **Visibility:** how far the owner's closed timestamp sits from its clock (§11.1.1). This is how fresh a copy's
    reads are and what a write pays for it.

  A unit can have quorum durability and stale reads, or present-time reads everywhere and one durable copy.

#### 11.1.1 Visibility: the closed-timestamp offset

The owner publishes a **closed timestamp** for each unit: a promise that no commit at or below it will ever appear. A
copy can serve any read at or below the closed timestamp it has received, once its watermark reaches it, without
asking the owner. Reads below a closed timestamp need no entry in the owner's timestamp cache (§6.2), since nothing
can be written beneath them. The closed timestamp's offset from the owner's clock is the visibility knob:

| Offset | Writes pay | Reads at a copy | Today's equivalent |
|---|---|---|---|
| **Trailing by δ** | Nothing extra | Exact up to δ old, or wait for the watermark | Follower reads, remote indexes |
| **Zero** | Nothing extra | Present-time reads go to the owner | A single node |
| **Leading by λ** | About λ per commit | Exact at the present, on any copy | Atomic replication |

- **Leading works by stamping the future.** The owner stamps a commit at `T = now + λ`, still above its clock as
  §6.2 requires, and sends it to every copy at once. Each copy applies it at *T*, so every copy switches at the same
  timestamp. The commit is acknowledged once the owner's clock passes *T* plus `max_offset`, so any read that starts
  after the acknowledgement, anywhere, has a timestamp at or above *T*. This is commit wait (Spanner) applied to
  visibility, as in CockroachDB's global tables. Proved, and without the `max_offset` a read can miss an
  acknowledged commit (§16.1).
- **A commit pays the largest lead among the units it writes,** and is stamped above the last timestamp of each,
  so every unit's commits stay in timestamp order (proved, §16.1). Leading stamps stay out of the HLC (§6.2).
- **With mixed leads, a shard's log is in timestamp order per unit, not across units.** A commit to a leading unit
  followed by one to a trailing unit carries the higher timestamp first (proved by counterexample, §16.1).
  *Decided (§17 Q21):* a shard may mix leads; whatever needs one timestamp order across units, a changefeed
  (§11.4) for one, merges the per-unit orders by closed timestamps. A shard whose units share one lead keeps the
  whole-log order of §9, and slice 1, with no leads, is unaffected.
- **λ has a floor.** Clocks cannot be synchronised better than the delay uncertainty allows (Lundelius–Lynch,
  proved, §16.1), so the price of present-time reads everywhere can never fall below it.
- **Knowing a copy is out of date is an expiry, not a notification.** A copy cut off by a partition cannot learn
  of a write. It can know how long its values are good for: it serves them as current only up to the closed
  timestamp it holds, and past that it waits, forwards to the owner, or refuses. Clock drift is bounded (§6.2), so
  owner and copy agree on that point within `max_offset` without exchanging messages.
- **A copy checks its own synchronisation.** Its error bound from its last exchange with the owner (round trip
  and elapsed time, §6.2) grows with drift; it serves present-time reads only while that bound is within
  `max_offset`, so a copy cut off from the owner stops on its own, within `(λ + max_offset)/(1 − ρ)` of the last
  closed timestamp it received. Without the check, a drifting copy can miss an acknowledged commit (proved,
  §16.1).
- **A silent copy never blocks writes.** The owner stamps above what it has closed and does not wait for copies to
  apply (only durability waits for them). A copy that misses a commit stops serving present-time reads at its last
  closed timestamp; it does not hold up the unit.
- **Tracked per unit, not per value.** The log carries every changed key, so a copy knows exactly which values
  changed; the guarantee is stated per unit.
- **The offset comes from declarations.** Read-mostly reference data leads, write-heavy data trails, and an SLA that
  asks for present-time local reads is what sets a lead (§11.1.3).

**In M8 only trailing ones are built,** one for the whole shard (slice 7, N-11). Leading ones need placement units, and
come with them in M9: with one unit a shard, every commit would pay the lead. A closed timestamp is sent with the place
in the log it was made at, and a follower serves beneath it only once it has applied that far.

#### 11.1.2 Placement: from declarations, then from use

Placement uses four sources, in the order they become known:

1. **Schema.** A reference that means ownership (a hierarchy, a parented edge, an entity's vectors, a cascading
   delete) puts both sides in one unit. A reference into a small, rarely written table gives that table a leading
   copy on every shard, like Citus's reference tables. A reference into a large table decides nothing yet.
2. **Declared queries.** Their joins and key predicates give the shape of what is used together before any traffic,
   and show which statements a placement can keep on one shard (as in Horticulture).
3. **SLA declarations.** Latency and staleness targets per statement or type: which statements may become
   cross-shard, which may read a trailing copy, and which data must lead.
4. **Use.** Each transaction's access set, recorded by unit, forms a weighted co-access hypergraph. The placer
   partitions it by minimum cut, copying a unit where that is cheaper than cutting it, as in Schism.

How each kind of data places:

- **Documents and hierarchies** are one unit each; use only moves whole units between shards.
- **Graphs** gain most from overlap. Power-law hubs make any disjoint partition cut many edges, so hubs get read
  copies of their neighbourhoods on the shards that traverse into them (SPAR; PowerGraph's vertex cut). Ownership
  stays with the source (§4.3).
- **Vectors** have two kinds of nearness. Their data stays with its entity (§5.1). The approximate index is a remote
  index (§10) partitioned by centroid, so a query probes a few partitions instead of every shard. Scatter-gather of
  every shard's top *k* (§11.2) remains the fallback, with the same recall as one shard.

#### 11.1.3 The limiting principle: never worse than a single shard

Taken literally this cannot hold: a commit that crosses owners is slower than a local one, and once the data
outgrows one machine there is no single shard to compare with. It holds in this checkable form:

1. **Correctness never depends on placement.** Placement changes cost, never results.
2. **Automatic placement is limited to moves that cannot slow a write.** It may add and drop trailing copies, lower
   a lead, and move whole units. It may split ownership only along boundaries that no declared statement whose SLA
   forbids cross-shard commits would cross. Raising a lead or a durability level is by declaration only.
3. **A change must beat the past.** A candidate placement is scored by replaying recorded access sets (cross-shard
   commits, hops, bytes copied). It is adopted only if it beats both the current placement and the single-owner
   placement by a margin that pays for the migration, with hysteresis so it does not oscillate, and it is reverted
   if measured use regresses.
4. **Placement starts single-owner.** Everything begins on one shard; splitting happens when size or load demands it.

The guarantee is against recorded history and declared SLAs. No adaptive scheme can promise it for workloads it has
not seen, and this one does not claim to.

Placement decisions are commits to the directory, so they are in the log, and a history replays deterministically
with its placement.

#### 11.1.4 Moving ownership

*A leader lost, rather than handing over,* is slice 7's case (N-4). It cannot say up to where it served. So it commits a
**lease** to the log, 3 s ahead, and serves nothing above it. Its successor finds the lease in its own log, and commits
nothing until its clock is `max_offset` past it. Proved (§16.1, `Failover.lean`). *Built in W3 for one replica, and in
W4 for several, in simulation*
(`knowledge.replica.lease`): the lease is renewed once half of it is used, with the next force, and an idle shard renews
nothing. A restart waits for the lower of the lease and its own clock plus `max_offset`, since every read before it was
its own; one down for longer than a lease does not wait. The rest of this section is about a planned move.

Moving a unit from owner A to owner B: A closes the unit at a handoff timestamp *H* and stops accepting commits on
it. *H* is at or above every commit in the unit's log, every read A served on the unit, **the unit's previous
handoff timestamp**, and **A's closed timestamp for the unit**. B stamps every commit on it above *H*, and B
takes over A's idempotency entries for it. Commit timestamps then still rise along the unit's history, no served
read is invalidated, whether the owner or a copy served it, and no resent commit is decided twice, across any
number of handoffs and whatever the nodes' clocks (proved, §16.1).

- **The previous handoff timestamp is part of the rule.** Without it, an owner that took the unit over and never
  read or committed could hand it on below reads an earlier owner served, and the next owner's commit would
  appear beneath them (proved by counterexample, §16.1). An owner therefore inherits its predecessors' timestamp
  caches in summary: everything they served is at or below *H*.
- **Moving the idempotency entries is part of the rule.** Without it, a commit resent to the new owner is
  committed twice (proved by counterexample).
- **The closed timestamp is part of the rule.** Reads served by copies are not in the owner's timestamp cache; the
  closed timestamp is what protects them. An owner with a lead closes ahead of its own clock, and a new owner whose
  clock is behind would stamp its first commit beneath reads copies served under the old owner's promise (proved
  by counterexample). With it, copies' reads survive any number of handoffs (proved, §16.1).

### 11.2 Horizontal distribution (big data)

A query on a horizontally sharded table is a scatter-gather run by the gateway:

- **Filters and aggregates:** each shard computes a partial result; the gateway merges.
- **Vector search:** each shard returns its local top *k*; the gateway merges to a global top *k*. A
  centroid-partitioned remote index narrows this to a few partitions (§11.1.2).
- **Joins:** shuffled between nodes when the two sides are sharded differently. Tables can be **co-sharded** on a
  shared key (for example orders by `customer_id`) so related rows sit together and joins stay local. A hierarchy
  (§3.3) is one placement unit, so it is co-sharded by construction.
- **Graph traversal:** each cross-shard hop is a round trip. Co-locating neighbourhoods, and read copies of hubs'
  neighbourhoods (§11.1.2), are the remedies.
- **Cross-shard commits** are needed only when a transaction writes units with different owners. How they commit is
  open (§17 Q20); placement exists largely to make them rare.

### 11.3 Vertical distribution (SLA routing)

Particular indexes are placed on dedicated index nodes, and the planner routes queries using them there. An index
node is a copy (§11.1) that holds indexes rather than rows, trailing its owners. Writes are not slowed by distributed
commit:

1. The row's shard leader commits atomically to its log, the source of truth.
2. Index nodes consume that log and apply changes in timestamp order, publishing a watermark (a *closed timestamp*).
3. A query at snapshot *T* sent to an index node waits until its watermark ≥ *T*, then answers.

"Always in sync" therefore means **never observed out of sync**: results are exact at their timestamp.

### 11.4 Changefeeds

The log, exposed as a subscription: committed row changes in timestamp order, plus watermarks. One mechanism feeds
remote indexes, read replicas, client streams (§7.2), and external consumers. Where a shard's units have different
leads, the feed merges the units' orders by their closed timestamps, holding a change until every unit it is
merged with has closed at or above it (§11.1.1).

**As built in slice 5,** for one shard and its clients (slice 5, C-8 and C-9; [slice-5-server.md](plans/slice-5-server.md)
§10, W5):

- **The promise.** A feed from *T* gives every change committed after *T*, once each, in commit-timestamp order, a
  commit's changes together, for any table filter. Each watermark *W* means no change at or below *W* is still to
  come, and watermarks only rise. Proved in the model (`Feed.lean`: `feed_seam`, `feed_final` and the rest), and the
  Java checked against it (`DifferentialTest`).
- **From the log, kept for a window.** A flushed log segment is deleted only once it is older than
  `knowledge.feed.window` (5 min by default), and no later than any feed still replaying it. A feed from inside the
  window replays the log, then takes the sequencer's published batches, with no gap and no repeat at the seam. A feed
  from before the window is refused (`feed too old`). A window of 0 keeps only what is not yet flushed. The disk this
  costs is the window's worth of log.
- **A watermark** is the applied watermark: a timestamp a read could be served at. It is sent as it rises, and every
  `knowledge.feed.every` (100 ms) even when it has not.
- **With a snapshot,** a feed first gives the rows at its start, then the changes after it.
- **Never blocking the sequencer.** A feed holds at most `knowledge.feed.buffer` changes (10,000). Past that it is
  lost, never waited for, and its reader opens it again from where it reached. Over a link the records are numbered,
  and a client that finds a gap, or a feed lost, subscribes again from its last position, so its caller sees no gap
  unless the window has passed.
- **In process too:** `Engine.feed(options)` gives the same feed to code in the engine's own runtime.

### 11.5 Planning, hints and audit

- Clients may give **hints** (prefer an index node, accept bounded staleness such as "up to 5 s old"). The planner may
  accept or refuse them.
- Every query can return, and the server can record, an **audit record**: the physical plan as run, nodes contacted,
  indexes used, snapshot timestamp, watermarks waited on, rows touched per step, hints accepted or refused, and
  timings. Clients have limited control over execution and full visibility of it.

---

## 12. Authentication and authorisation

### 12.1 Authentication: pluggable

An authenticator SPI. MVP: built-in users with salted password hashes plus API tokens. Later: LDAP, Active Directory,
OIDC/SAML single sign-on, and host users and groups (PAM). External identities and groups map onto internal roles.

*As built in M6:* the mechanisms are fixed, not an SPI yet: SCRAM-SHA-256 for passwords and a token mechanism, both
in `knowledge-auth`, which reads stored verifiers from `$credential` through its `Verifiers` interface (§12.2).
External authentication is M11.

### 12.2 Authorisation: internal

- **Roles and grants** on databases, schemas, tables, columns, graphs and indexes.
- **Row-level security** policies, enforced at row access, so they cover queries, graph hops (§4.4) and vector
  results (§5.3) alike.
- **Engine privileges:** `TRUSTED_CLOCK` (§6.2), `COMMIT_PRIORITY` (§7.3), `READ_UNCOMMITTED`, `AUDIT_READ`, and
  cluster administration.
- Every privilege check and every use of `TRUSTED_CLOCK` or `COMMIT_PRIORITY` is recordable in the audit log.

**Decided for M6** ([slice-M6-auth.md](plans/slice-M6-auth.md), ruled 2026-12-20):

- **Grants are on tables, their columns, and ownership** (its A-4). Graphs, embedding spaces and indexes have no
  grants of their own: reading through a graph needs `SELECT` on the tables it reads, and changing a graph, space or
  index needs ownership of its tables. One shard has one namespace, with no databases or schemas. This narrows the
  list above, so that no second permission covers the same rows.
- **Principals are roles** (A-2), and are kept with grants, row policies and credentials in the catalog as system
  objects (A-3). A row policy is a predicate in the plan IR's scalar expressions (A-6), enforced at row access in
  `Transaction`'s reads (A-7). A row the role cannot see is absent.
- **A session proves a password (SCRAM-SHA-256) or a token (HMAC over both nonces) without sending it** (A-8),
  because TCP links are not yet encrypted (§17 Q28).
- `COMMIT_PRIORITY` (used since slice 6) and `READ_UNCOMMITTED` are grantable, the second with nothing to use it on until `READ
  UNCOMMITTED` isolation (A-13). A stored security audit records logins, changes to roles and grants, and each
  session's use of a privilege. Recording every check is not done, since that is one per row under row security (A-14).

**As built in slice 6** (its P-7 and P-12, 2026-12-21 and 2026-12-22):

- **`EMBED`,** a table action, allows writing an entity's vectors and taking embedding work without `UPDATE`, so an
  embedder's role cannot change the text. `UPDATE` on the table allows both too. Taking work also needs `SELECT` on the
  source columns. It has no row policies of its own, and under row security reaches the rows the role reads. Coverage
  counts every row, so a role that cannot see them all leaves a version uncovered.
- **`COMMIT_PRIORITY`** allows a priority transaction (§7.3) and nothing else. Seeing and ending others' needs `ADMIN`.
  A refused writer is told what is claimed and since when; who holds it is for `ADMIN`.
- **`$audit` records the beginning and end of every priority transaction,** not only a session's first use of the
  privilege, since each one blocks others.

**As built in M6** ([slice-M6-auth.md](plans/slice-M6-auth.md) §10, W0 to W6, 2026-12-20 to 2026-12-21):

- **The catalog's security objects** are `$role`, `$member`, `$grant`, `$policy`, `$credential` and `$audit`, each
  row format 1, written by commits as tables are. `$table` format 7 adds a table's owner and its row-security flag; a
  format 6 row reads as `$owner`'s without row security. Dropping a table drops its grants and policies.
- **`Access`** is a role's closure by membership, its privileges, grants, ownership and the policies that apply, built
  at a snapshot and cached per role and catalog version. A transaction keeps the access it began with (A-15). Code
  holding a `ShardEngine` is `$owner` and unrestricted; `ShardEngine.as(role)` acts as a role, and a session acts so
  once it has logged in.
- **What a role sees** is only what it holds a grant on or owns; anything else answers as absent (A-20). Whole-row
  reads need `SELECT` on every column (A-5). Any role may create a table and owns it (A-22).
- **A row policy** is plan-IR text over the row's columns, `$session.role` and `$role.<name>`, compiled once per
  `Access` and OR'd per action. A row passes only if its predicate is true. The filter is in `Transaction`'s reads,
  so queries, hops, fetches and vector hits see the same rows. A write past a `CHECK` is refused; an update or delete
  of a hidden row is refused as absent, or deletes nothing. The engine's own reads (reference checks, cascades) are
  not filtered, and A-7's known leaks stand.
- **Authentication** (§12.1): SCRAM-SHA-256 for passwords, at 600,000 PBKDF2 iterations by default, and tokens
  (`kvt_<id>_<secret>`, a 256-bit secret, kept only as a verifier) proved by HMAC over both nonces. The crypto is the
  JDK's, named only in `knowledge-auth`, and works under native-image with empty config. A wrong password and an
  unknown role are refused alike, with a salt derived from a server secret. Failed logins are delayed per name,
  doubling from 100 ms to 10 s. Nothing runs on a link before its login; a request heard first waits for it.
  A refused login's link is closed.
- **Privileges:** `TRUSTED_CLOCK` is honoured where a transaction begins; `COMMIT_PRIORITY` too, since slice 6.
  `stream.inflight` and `sessions.max` are role attributes, the tightest inherited (§17 Q8). Idempotency keys are
  widened with the role, so one role cannot learn or block another's (A-17, ruled as built).
- **The audit** (`$audit`): logins and refusals, every change and refused change, and each session's first use of a
  privilege (every use with `knowledge.audit.privileges=all`). A change's record is in its own commit; the rest ride
  the next log force. Pruned after `knowledge.audit.retention` (30 days); read with `AUDIT_READ`. Peer addresses are
  not recorded until the runtime exposes them. Left open: §17 Q32.
- **Shown by:** the suites run a second time through the client as a role without `ADMIN`, under a grant and a policy
  on every table, with the same answers; a leak scan of every byte on the wire, the logs, the audit and exceptions
  finds no password, salted password, token secret or stored verifier (save one set over the link, §17 Q28); a
  policy costs at most 1.5 times its absence for a read or a scan; and the native binaries log in by password and by
  token.

---

## 13. Deployment modes and interfaces

| Mode | Shape |
|---|---|
| **Embedded** | Runtimes spawned inside the application's JVM, linked over the in-VM transport. No network. |
| **Server** | A server runtime and the shard replica it spawns, with its indexes; clients connect over the network. A gateway in front of it comes with M9. |
| **Cluster** | A server runtime on each machine spawns gateway, shard-replica and index-node runtimes, linked by elektro-Q. |

- **Wire protocol:** typed, reflection-free messages over [elektro-Q](../../atchung/elektroq/README.md), the leading
  candidate. It provides pluggable transports (in-VM, TCP, UDP), request/reply correlation and proven native-image
  builds. Since envelope v2 its frame header is an [intrabuf](../../intrabuf/README.md) record, and message payloads
  can be intrabuf `@IntrabufMessage` records.
- **Message schemas:** every protocol message is an intrabuf record with a declared compatibility mode, normally
  `BACKWARD` or `FULL`. A cluster in the middle of a rolling upgrade then has nodes on adjacent builds that still
  understand each other, and a peer whose schema it cannot read (another major version, or a schema changed without
  a version bump, caught by the fingerprint) is refused before decoding instead of misread. The engine's protocol
  version policy (which build pairs must interoperate) is set on top of this.
- **Client API:** a native Java client (sessions, transactions, commit futures, changefeed streams) for both embedded
  and remote use.

**As built in slice 5** ([slice-5-server.md](plans/slice-5-server.md) §10, W1 to W6):

- **Embedded:** `KnowledgeEmbedded.start(dir)` (§11.0). From M6 its session acts as the built-in `$owner` role
  without credentials, over the in-VM link only, and `start(dir, credentials)` names a lesser role; the engine in
  process is unrestricted (M6's A-12). **Server:** the server runtime spawns its shard replica, as a
  child process by default, and the shard replica accepts clients. There is no gateway until M9 (slice 5, C-2).
  **Client:** `KnowledgeClient.connect(address)`, which answers the same `Engine` an embedded engine does.
- **The protocol** is `knowledge-wire`'s intrabuf records, named `knowledge.wire.<Record>`. Requests are `BACKWARD`
  and replies and feed records `FULL` (slice 5, C-15), and an architecture guard holds every record to one of the two.
  Rows, the plan IR and IDs travel in the engine's own versioned codecs, as bytes. Definitions travel as records, so
  the server registers a schema from its definitions, and the codecs stay with the client.
  - A golden payload of every record is read back by each build, so a record whose structure drifts is caught.
  - The rules for which builds must interoperate wait for the first release.
- **What a link carries in one message:** up to the runtime's frame of 64 MiB over TCP and UDS. A page of a scan or
  a query holds 1,000 rows, and stops early once its rows pass 16 MiB, so the largest page, with a row of the largest
  size a commit can hold, still fits.
- **Not built:** the Postgres wire protocol and JDBC (§17 Q4).
- **Compatibility:** JDBC driver and/or the Postgres wire protocol, for existing tools. Later; see §17.

**As built in M6** ([slice-M6-auth.md](plans/slice-M6-auth.md), W4 and W6):

- **Every client logs in.** `KnowledgeClient.connect(address, credentials)` and `KnowledgeEmbedded.start(dir,
  credentials)` log in by password or token, and again on each reconnect. The workload binary reads
  `KNOWLEDGE_ROLE` and `KNOWLEDGE_PASSWORD`, or `KNOWLEDGE_TOKEN`, from its environment. Only an in-VM link may log in
  as `$owner` without credentials.
- **Security travels as two records,** `Secure` (any change) and `Inspect` (any read), with `ReadAudit` for the audit;
  `Requests.PRIVILEGE` names what each request needs, and a guard holds every request to it. `AccessDenied` keeps its
  type across the link. A client caches table definitions; after a schema change made elsewhere it calls
  `forgetSchema()` (§17 Q30).
- **The server refuses to start** with no login role holding `ADMIN` and a password, when it accepts clients beyond
  in-VM; `knowledge-server --init-admin <name>` makes one. It refuses plain TCP beyond loopback unless
  `knowledge.listen.plaintext=true` (§17 Q28).
- **Native:** the server and client binaries build with empty reachability config and log in by password and by
  token over UDS and TCP.

---

## 14. Module layout

Maven, groupId `dev.vexelray.knowledge`, Java 25. Dependencies point strictly downward; an architecture test
enforces it. Modules fall into three layers, and only the top two ever depend on `vexelray-runtime`:

**Libraries** (no threads, no runtime; slice 1 builds the first eight):

| Module | Contents | From |
|---|---|---|
| `knowledge-api` | Value and column types, definitions, public interfaces, SPI interfaces (index, authenticator). JDK only. | Slice 1 |
| `knowledge-encoding` | Order-preserving keys, row codec, varints, checksummed framing. | Slice 1 |
| `knowledge-time` | HLC, timestamps, timestamp cache. Clock sync with clients later. | Slice 1 |
| `knowledge-storage` | File abstraction, log, memtable, segments, manifest, flush, merge and GC, recovery. | Slice 1 |
| `knowledge-index` | The index SPI and the B-tree secondary index. | Slice 1 |
| `knowledge-txn` | Catalog, transactions, read path, the commit sequencer (validation, ranking, group commit), idempotency. | Slice 1 |
| `knowledge-shard` | One shard assembled from the above. | Slice 1 |
| `knowledge-testkit` | Driver threads, fault-injecting files, manual clock, history checkers. Test use only. | Slice 1 |
| `knowledge-index-graph` / `-vector` | Adjacency and vector indexes. | Later |
| `knowledge-expr` | Typing and evaluation of the plan IR's scalar expressions; the IR's codec. | Slice 2 |
| `knowledge-query` / `knowledge-exec` | Analyser, planner, `EXPLAIN`; executor, fetch plans, audit records, later scatter-gather. The plan IR and the typed query builder are in `knowledge-api`. | Slice 2 on |
| `knowledge-processor` | The annotation processor: entity codecs, catalog definitions, metamodel, schemas. Compile time only. | Slice 2 |
| `knowledge-auth` | The authenticator SPI, SCRAM-SHA-256 and tokens at both ends, verifiers. No server code, so the client uses it. Roles, grants and row security are in `knowledge-txn`, beside the catalog. | M6 |
| `knowledge-raft` | Raft as published: elections and log replication, as a function of its inputs. The JDK alone; no thread, clock, file or link. | Slice 7 |

**Daemons and wire** (depend on `vexelray-runtime`): `knowledge-shard-runtime` (the step and status daemons,
`ShardStarter`, `Wake`, `ShardStatus`; slice R), `knowledge-shard-replica` (the shard-replica runtime's entry; slice
R; with `Sessions` and `Feeds` from slice 5), `knowledge-acceptance` (the acceptance workloads as daemons, and their
runtime's entry), `knowledge-wire` (the protocol's intrabuf records; slice 5), `knowledge-client` (the client runtime
and `ClientEngine`, naming no server code; slice 5), `knowledge-vouch` (vouches to the runtime's processor for the
engine's handles `Txn`, `Rel` and `QueryResult`, so they may cross a `@Local` topic; on the processor path of the
modules that run that processor, compile time only and in no binary; slice 5, G7), and later `knowledge-gateway` and
`knowledge-index-node`. Each runtime entry is in a module of its own: the runtime's processor compiles one per
compilation.

**Deployables and checks:** `knowledge-embedded` (a server and its client in the application's JVM; slice 5),
`knowledge-server` (the server runtime and the one binary; slice R), `knowledge-workload` (the native acceptance
binaries, and the server's; slices R and 5), `knowledge-architecture` (guards, test scope).

---

## 15. Milestones

The **MVP is M0–M7**: a complete single-node engine, embedded and server, with the full transaction model.
Distribution (M8+) is designed in throughout but switched on afterwards. Milestones are delivered in slices, each
with its own plan in `docs/plans/`:

| Slice | Milestones | Plan |
|---|---|---|
| **1** | M0–M2: the single-node core, as libraries | [slice-1-single-node-core.md](plans/slice-1-single-node-core.md); done 2026-11-28 |
| **R** | The shard hosted by `vexelray-runtime` daemons (the runtime's R6), as soon as the runtime reaches R3 to R5 | [slice-R-runtime.md](plans/slice-R-runtime.md); done 2026-12-06 (§11.0, *As built in slice R*). Cluster replication, R6's second half, is M8 |
| **2** | M3, plus foreign keys, check constraints, online index builds, hierarchies, extensions, `decimal`, arrays, `json` | [slice-2-objects-and-queries.md](plans/slice-2-objects-and-queries.md); done 2026-11-30 |
| **3** | M4: edge entities, graph declarations, traversals (hops and bounded reach) | [slice-3-graph.md](plans/slice-3-graph.md); done 2026-11-30 |
| **4** | M5: vector sets, scoring modes, flat and HNSW indexes, synchronous embedding versions (asynchronous ones are M7) | [slice-4-vectors.md](plans/slice-4-vectors.md); done 2026-12-04 |
| **5** | M7's first half: the wire, sessions, the client (remote and embedded), changefeeds, streamed micro-commits | [slice-5-server.md](plans/slice-5-server.md); ruled 2026-12-06, built by 2026-12-17 (§7.2, §8, §11.0, §11.4 and §13, *As built in slice 5*). Its latency bounds (C-16) were set 2026-12-17, at twice the measured numbers. The gateway runtime moves to M9 (its C-2) |
| **M6** | M6: built-in authentication, roles, grants, row security, the engine privileges, a stored security audit (its A-1). Before slice 6, which needs its `COMMIT_PRIORITY` | [slice-M6-auth.md](plans/slice-M6-auth.md); ruled 2026-12-20, built by 2026-12-21 (§1, §4.4, §5.3, §12, §13, *As built in M6*). Its latency bound (A-21) was set 2026-12-21: a policy costs at most 1.5 times its absence |
| **6** | M7's second half: priority transactions, asynchronous embedding versions; after M6 (slice 5, C-1) | [slice-6-priority-and-embedders.md](plans/slice-6-priority-and-embedders.md); ruled 2026-12-21, built by 2026-12-22 (§5.5, §6.4, §7.3 and §12.2, *As built in slice 6*). It closes the MVP. No bound is set on embedding (its P-16) |

**Slice 7** is M8, replication: [slice-7-replication.md](plans/slice-7-replication.md), ruled 2026-12-22, built up to
three servers that replicate and fail over, sessions that outlive a link, and clients that find the leader (W7).

**The MVP is built (2026-12-22).** Of what §6 and §7 design for one node, it closes without these, none of which has a
slice:

- `SERIALIZABLE` and `READ UNCOMMITTED` (§6.5; slice 6, P-1);
- a client clock synchronised with the server, and with it aborting locally at the deadline (§6.2, §6.3);
- an end to transactions left open, and "snapshot too old" (§6.3, §7.4, §17 Q33);
- the engine retrying a single statement by itself, and escalation for a client that keeps losing (§6.4, §17 Q14).

| # | Milestone | Done when |
|---|---|---|
| **M0** | Skeleton | Modules build; architecture test enforces layering; a trivial binary builds with `native-image` in CI. |
| **M1** | Storage | Log, version store, crash recovery, tables with typed rows, primary-key and B-tree access. Crash tests, including killing the native binary mid-write. |
| **M2** | Transactions | HLC, snapshot isolation, deadline X, conflict ranking, sync and async commits, idempotency keys, read tracking. Concurrency tests check for anomalies. |
| **M3** | Objects and queries | `@Entity` types and references through the processor; the typed query interface (§3.1), planner and executor; `EXPLAIN` and audit records. |
| **M4** | Graph | Edge entities and references as edges, graph declarations, adjacency indexes, source co-location, traversal queries, reference delete rules. |
| **M5** | Vectors | Vector sets with embedding keys and instructions, coefficients, scoring modes, flat index, then HNSW with re-scoring and filtering. Recall measured against flat. Several embedding versions per semantic index, synchronous versions, default switch (§5.5). |
| **M6** | Auth | Built-in authentication, roles, grants, row-level security across queries, graph and vector; engine privileges. |
| **M7** | Server | Wire protocol, Java client, streamed micro-commits with changefeeds, priority transactions. Asynchronous embedding versions: embedders, backfill, coverage watermark (§5.5). |
| **M8** | Replication | Raft per shard, quorum commits, failover, follower reads by watermark, trailing closed timestamps (§11.1.1). Sessions that outlive a dropped link. Clusters behind a TCP proxy, formed and repaired offline. |
| **M9** | Horizontal | Leading closed timestamps (§11.1.1). Placement units and the directory, ownership handoff, scatter-gather, cross-shard commits, placement from declarations and use (§11.1), distributed `SERIALIZABLE`. |
| **M10** | Vertical | Index nodes, log-fed remote indexes, routing and hints. |
| **M11** | External auth | LDAP, AD, SSO, PAM. |

---

## 16. Testing approach

- **Deterministic simulation:** clock, network and disk sit behind interfaces so a whole cluster can run in one
  process with seeded faults (clock skew, delay, partitions, crashes), in the style of FoundationDB's testing.
- **Anomaly checking:** concurrent workloads checked against each isolation level's guarantees (Jepsen/Elle-style
  history checking).
- **Recall:** every approximate vector index is measured against the flat index on fixed datasets.
- **Native-image:** the conformance suite also runs against native binaries.

### 16.1 Proofs

Protocols are proved before they are built. [`proofs/`](../proofs/README.md) holds an executable Lean model of the
single-node commit protocol (`KnowledgeProofs/`). It proves that the log is in timestamp order, reads are stable and
repeatable, there are no lost updates, committed always wins, a batch is deterministic, and resending is safe. It
also proves the clock bounds: the round-trip offset bound, safe deadline prediction, the HLC's lead, and the
Lundelius–Lynch lower bound. It found six flaws by counterexample. Three are fixed in §6.2: reads waiting only for
the clock (`clock_wait_not_enough`), trusted stamps below the clock (`honour_past_hides_write`), and the trusted
window's precedence (`window_admits_advantage`, fixed by `clamped_advantage`). The fourth, per-client starvation
(`starvation`), is documented in §6.4 with a proposed fix (Q14). The fifth, a handoff timestamp below the
previous one (`forget_floor_breaks_read`), and the sixth, a handoff timestamp below the owner's closed
timestamp (`forget_closed_breaks_read`), are fixed in §11.1.4.

- **Distribution's proof targets (§11.1), before M8 and M9:**
  1. *Done* (`Copies.lean`, one owner and whole-stream copies). Closed timestamps leading the clock: a copy's
     reads are exact and never disagree with another's (`copy_read_exact`), a commit acknowledged after its commit
     wait is seen by every later present-time read on every copy (`acked_seen`), a lead of at least `max_offset`
     makes present-time reads local (`present_read_local`), and commit wait without `max_offset` lets a read miss
     an acknowledged commit (`no_wait_misses`).
  2. *Done* (`Expiry.lean`, over drifting real-valued clocks). Expiry under drift: a copy reads the time as its
     Cristian estimate of the owner's clock and serves only while that estimate's error bound, computed from its
     own round trip and elapsed time, is within `max_offset`. Then its reading is within `max_offset` of the
     owner's clock (`fresh_synced`, the bound `Copies.lean` assumes), owner and copy agree on the expiry within
     `max_offset` (`serves_owner_near`, `owner_below_serves`), a cut-off copy stops serving present-time reads
     within `(λ + max_offset)/(1 − ρ)` of the owner's last close (`cut_off_stops`), commit wait holds in real
     time (`acked_reading`), and the lead must cover `max_offset` plus the closed timestamp's drift-inflated age
     (`serves_if_lead_covers`). Without the check, a drifting copy misses an acknowledged commit
     (`unchecked_misses`).
  3. *Done* (`Handoff.lean`, one unit, any number of nodes and handoffs). Ownership handoff (§11.1.4): timestamps
     keep rising along a unit's history (`log_ordered`), no served read is invalidated (`read_exact`), and no
     resent commit is decided twice (`no_double_commit`). It found that *H* must also be at or above the previous
     handoff timestamp (`forget_floor_breaks_read`), and showed that moving the idempotency entries is needed
     (`forget_seen_commits_twice`).
     *Combined with copies* (`Moving.lean`): every read served by any copy, under any owner, stays exact across any
     number of handoffs (`copy_read_exact`). It found that *H* must also be at or above the owner's closed
     timestamp (`forget_closed_breaks_read`).
  4. *Done* (`Partial.lean`, one shard of several units, copies of some of them, a lead per unit). A copy holding
     only some units serves exact reads (`partial_read_exact`), reads at one timestamp on different copies are
     parts of one snapshot (`cross_copy_snapshot`), and each unit's commits are in timestamp order
     (`unit_ordered`). It found that mixed leads put a shard's log out of timestamp order across units
     (`mixed_leads_unordered`), and that an HLC following §6.2 refuses a leading stamp (`hlc_refuses_lead`); both
     are recorded in §11.1.1, §6.2 and Q21.
- **Slice 2's proof targets, before T4 and T7:** *Done.* The commit model has guards: keys and ranges a commit
  relies on without writing them, refused like write conflicts (`guards_hold`). With a reference guarding the row
  it names and a delete guarding the range of references to it, references never dangle at any timestamp
  (`References.lean`, `no_dangling_ref`); without the range guard they do (`unguarded_dangles`). An index
  backfilled at its creation timestamp, below the applied watermark, is exact from its publication on, and its
  reads are stable (`Backfill.lean`, `backfill_exact`); published before the backfill finishes, it misses rows
  (`early_publish_misses`).
- **Slice 6's proof targets, before its W1 and W4:** *Done, and built since.* The commit model has claims. They are
  exclusive (`Claims.lean`, `claims_exclusive`), nobody writes what is claimed (`claimed_untouched`), and a commit under
  its claims wins however long it took (`claimed_commit_wins`). Whoever holds none is still bound by X
  (`deadline_still_bounds`). Without holds a priority transaction can lose (`unheld_guard_loses`). For asynchronous
  embedding versions, a guarded vector matches its entity (`Coverage.lean`, `vector_matches`), what the tracker reports
  is sound and never falls (`coverage_sound`, `coverage_rises`), and a snapshot already taken never sees a later vector
  (`late_vector_unseen`). Two limits: the model takes a digest to be the sources themselves, so a collision is outside
  the proof, and it follows one commit at a time, where the tracker follows batches. That difference hid a fault the
  full build found (slice 6 §6.6).
- **Slice 7's proof target, before its W1:** *Done.* A shard whose leader is lost and replaced, without its help and
  perhaps without its knowledge (`Failover.lean`). Raft itself is taken as given, not proved again (its N-3, ruled by
  the author). With a lease in the log, commit timestamps still rise along it (`log_rises`), and no read by any leader
  or follower is changed by a later leader's commit, whatever the clocks (`reads_stay`). A commit resent to a new leader
  is applied once (`commit_once`). With clocks within `max_offset`, a read at a leader sees every commit made before it
  began (`acked_seen_after`). Without the lease a read is changed (`no_lease_breaks_read`), and a leader that decides
  before a record of its own is committed applies a resent commit twice (`early_decide_twice`).
- **The model is an oracle.** Its definitions are computable, so the Java sequencer and anomaly tests run the same
  histories through both and compare, with claims, releases and guards among them.
- **Deadlock is refused, not timed out.** Daemons can only deadlock through a cycle of blocking asks; the runtime's
  processor already has the graph and can refuse such a cycle at compile time. Priority transactions' claims
  never wait, since one that meets another is refused at once, so they need no lock order (slice 6, P-4).
- **Direction: proofs as build output.** A protocol DSL whose one source generates the Java daemons, the Lean model
  and the documentation, with the build failing when an invariant breaks: exhaustive small-scope checking on every
  build, and hand-written proofs re-checked every build. Prior art: P, Ivy, IronFleet. It needs a discrete,
  non-commutative timeline that Pontif's refinement proofs do not express today (§17 Q11).

---

## 17. Open questions

Questions marked *provisional* have a default that slice 1 builds on and that is cheap to revisit.

1. **Tentative commit window.** Should a higher-ranked transaction be able to displace a commit within a short
   window, rather than "committed always wins" (§6.4)? That honours ranking more fully, but makes synchronous
   commits take at least that window. *Provisional: committed always wins.*
2. **Defaults for X, R, `max_offset` and the ranking clamp δ (§6.2),** and whether X is per database, per role or per
   session. *Provisional: X = 10 s, R = 5 min (cap 1 h), `max_offset` = 500 ms, δ = `max_offset`, per engine.*
3. ~~Delete cascade default for graph nodes.~~ **Decided:** edges are references, so deletes follow each
   reference's `on delete` rule, default `RESTRICT` (§4.2).
4. **Postgres wire compatibility.** Worth the cost for tool support, or JDBC only? Lower priority now that the
   object model is the interface (§3.1).
5. ~~Free-node property typing.~~ **Decided:** there are no free-standing nodes or edges; every node is an entity
   and every edge a reference or an edge entity (§4.1).
6. **Vector API under native-image.** Verify support; decide whether SIMD is in the MVP. *Decided for slice 4
   (2026-11-30): scalar kernels only.* *Checked (2026-11-30, slice 4 V0, GraalVM for JDK 25.0.3, x86-64 with AVX2):* an
   eight-lane `FloatVector` loop in the fixed order reproduces the scalar kernel's bits exactly (0 of 1,600 differ), and
   builds and runs under native-image with empty reachability config. On the JVM it is about 4× faster than scalar (about
   28 ns against 110 ns per 384-dimension dot product); under native-image it is about 14× *slower* (about 1,500 ns),
   evidently because the image does not compile it to vector instructions. So the Vector API is not worth adopting for native
   deployables as things stand; a JVM-only kernel, or hand-written kernels behind Panama (§5.3), remain the options.
7. **Placement, replication and rebalancing (§11.1).** *Provisional:* partitioning and replication are one
   mechanism: one owner per key, copies filtered to placement units and allowed to overlap, with durability and
   visibility (the closed-timestamp offset, trailing to leading) as separate knobs per unit. Placement starts
   single-owner, is guessed from the schema, declared queries and SLAs, then follows recorded use, and is limited
   by "never worse than a single shard" as §11.1.3 makes it checkable. *Open:* the cost model and margins for
   adopting a placement; how SLAs are declared; how small a placement unit may get before the directory costs more
   than it saves; how hub copies in a graph are chosen. *Decided for slice 7 (2026-12-22):* replication comes first,
   for a whole shard (Q34).
8. **Untrusted clients and streaming.** May untrusted clients use streamed micro-commits, and with what limits?
   *Decided for slice 5 (2026-12-06, its C-12):* yes, with server timestamps only, and at most
   `knowledge.stream.inflight` (1,000) micro-commits per session without an outcome. Every session is untrusted
   until M6, which turns the limit into one per role. *Built in slice 5:* a stamp or trusted snapshot from a session is
   refused, and the client never sends past the limit. *Decided for M6 (2026-12-20, its A-18):* the limit is an
   attribute of a role, `stream.inflight`, with `sessions.max` beside it. A session takes the tightest of its role's
   and the roles it inherits, and `knowledge.stream.inflight` is the default. *Built in M6 (2026-12-20, W5):* a session's
   micro-commits in flight are bounded by its role's `stream.inflight`, and a login past `sessions.max` is refused once
   its proof has passed.
9. **Intrabuf on disk.** Use intrabuf for log and segment records (§9), or a hand-written format there and intrabuf
   only on the wire? Depends on how its compatibility modes hold up over many releases of stored data.
   *Provisional: hand-written formats in slice 1.*
10. ~~Runtime spawning.~~ **Decided** (`vexelray-runtime`'s Q12–Q14, 2026-11-29; slice R, 2026-11-30): both in-VM
    and child process, chosen per spawn and overridable by a setting; one binary holding every runtime kind, chosen by
    `--runtime`; a child process's failure reported to its parent as link states, with restarts. Several replicas
    per machine: a count on the spawn, chosen at launch, each instance with its own settings (the runtime's Q22,
    ruled 2026-11-30, built 2026-12-05; slice R runs one shard per server, and M9 counts them).
11. **The query language and the protocol DSL (§3.1, §16.1).** *Decided:* the interface is a typed object model,
    like JPA rather than JDBC, and SQL is at most a compatibility layer. *Decided (2026-11-29, slice 2):* the
    **plan IR is the contract.** Queries are IR values, plain data with a versioned codec, built first by a typed
    Java API over the processor's metamodel. The IR's predicates are the fragment refinement types express, so a
    Cardinal front end can compile to it later and the engine can re-prove what it receives, without changing the
    engine. *Open:* whether the protocol DSL (§16.1) is that same front end, and where its timeline construct lives.
12. **A columnar memory layout.** SIMD systems over entities (§3.2) want struct-of-arrays columns; the durable store
    is rows. A columnar in-memory table for hot data, with the row store beneath for durability, is the likely
    shape. Slice 1's interfaces should not assume rows all the way up.
13. **Determinism of SIMD arithmetic** for vector scoring (§5.3) and entity systems (lockstep and rollback netcode
    need the same bits on every machine): integer or fixed-point accumulation, or a fixed float reduction order?
    *Decided for vector scoring (2026-11-30, slice 4):* one fixed reduction order, which every kernel must reproduce bit
    for bit: `float32` (and `float16`, widened) summed in 8 accumulators, element *i* into accumulator *i* mod 8, no
    fused multiply-add, combined as (0+4, 1+5, 2+6, 3+7), (0+2, 1+3), (0+1); `int8` summed exactly in `int32`. *Open:*
    entity systems.
14. **Per-client starvation (§6.4).** Escalate a repeatedly conflicting retry to a short pessimistic transaction
    with write intents? After how many conflicts, and does it need a privilege? *Left open by slice 6 (2026-12-21, its
    P-7):* its claims are the mechanism, but letting any client claim after a few conflicts lets any client block rows,
    so it waits for numbers from real contention. The claims are built (2026-12-21); a client that keeps losing can be
    given `COMMIT_PRIORITY` meanwhile.
15. **Embedders (§5.5).** External clients only, or an engine-hosted runtime kind that runs models? *Provisional:
    external clients on the changefeed; the engine runs no models.* *Decided (2026-12-21, slice 6, its P-8 and P-9):*
    external clients only. They ask the engine for work rather than tail the changefeed. *Built in slice 6
    (2026-12-22):* `Engine.take`, and the client library's `Embedder`, which runs the application's model.
16. **Queries on a partly covered embedding version (§5.5).** Wait for coverage, return partial results with their
    coverage, or fall back to the default version? *Provisional: wait, with a hint to accept partial results.*
    *Decided (2026-12-21, slice 6, its P-13), the other way round:* answer at once and report the coverage, and wait
    only when asked, before the snapshot is taken. *Built in slice 6 (2026-12-22):* `TxnOptions.covering`, and the audit
    record's coverage and stale results.
17. **Entity ID layout (§3.4).** *Decided:* 96 bits now, widened to 128 by zero-padding with existing IDs kept
    verbatim. *Provisional:* the bit allocation in §3.4's table; when to widen (a generator or classifier count
    nearing its limit), and whether a database widens all at once or reads both widths for a time.
18. **ID generators (§3.4).** How generator ids are handed out and kept unique. 16 bits is too few to never reuse,
    so a generator id is a lease: reusable once its last holder's reserved timestamps have passed, since the
    timestamp then keeps the IDs apart. Where the lease registry lives (the catalog?) is open;
    how a generator survives a restart without reissuing an ID it handed to a transaction that then aborted; and how
    a remote client gets IDs before commit without a round trip per insert. *Provisional: one generator per shard,
    its id in the shard's manifest; it reserves timestamps ahead in the log and resumes above the last reservation.
    Later, gateways lease blocks of IDs to their clients.* *Decided for slice 5 (2026-12-06, its C-11):* a client's
    session leases blocks of IDs per classifier (256 by default), which the shard's generator allocates when asked,
    so an insert costs no round trip. A block not used up is a gap, like an abort's. With no gateway until M9, the
    session holds the lease. *Built in slice 5:* the client asks for the next block once half of one is used. The
    server keeps no lease: an allocated ID is unused until written, whoever writes it, and the server reads before
    writing a new one, so a client cannot overwrite a row by passing its ID as new. So a block outlives a lost link.
    An insert does not wait for its answer; the transaction's next call, or its commit, waits for every such answer
    first.
19. **Finding a hierarchical entity by ID alone (§3.3).** An ID index per hierarchical type, as provisional, or IDs
    that carry their root so the path can be found without one? *Provisional (slice 2): the ID index, unique,
    maintained in the writing transaction.*
20. **Cross-shard commits (§11.2).** Two-phase commit, or a timestamp every owner can check against its own state so
    each decides alone in one round (as in Accord, and the deterministic line from Calvin)? Synchronised clocks and
    the deadline rule already lean toward the second.
21. ~~Mixed leads in one shard.~~ **Decided:** a shard may mix leads. Its log is in timestamp order per unit, and
    whatever needs one order across units merges the per-unit orders by closed timestamps; leading stamps stay out
    of the HLC (§11.1.1, §6.2). Giving each shard one lead instead would keep the whole log in order but tie
    visibility to placement.
22. **Graph declarations and traversal (§4).** *Decided (2026-11-30, slice 3):* a graph is declared by `@Graph` on an
    interface naming its node types, edge types and the references that are edges; traversal is chained hops and
    bounded variable-length reach, and a reach returns each node once, at its shortest depth, breadth first from each
    start. *Open:* shortest paths, path enumeration and pattern matching (SQL/PGQ `GRAPH_TABLE`).
23. **Mixed node types in one traversal step.** A step whose labels reach several node types needs a source whose rows
    are of one of several tables (a union shape). *Provisional (slice 3): one node type per step; a mixed step is
    refused.*
24. **Embedding spaces (§5).** *Decided (2026-11-30, slice 4):* a version is declared by `@Embedding` on an interface,
    one per version; HNSW is kept in its own files, caught up from the log; slice 4 builds synchronous versions only.
    *Provisional (slice 4):* a space's vectors are a hidden table per space and type under the entity; staleness is a
    digest of the source fields and the instruction, not the entity's version; scores are computed in `float32`, ties
    ranked by entity ID; a search covers one entity type; HNSW nodes are vector versions with visibility intervals,
    kept current by a step, a query scoring the not-yet-applied tail flat; pre-filter below 2,000 rows or a tenth.
    *Decided (2026-12-01, slice 4 V4):* the HNSW search beam is ef = max(2k, 128), not max(2k, 64), and the
    recall bar of 0.95 is held on embedding-like data (clusters in a low-dimensional latent space, projected up, with
    noise). Data with no structure, isotropic blobs and the uniform cube in all 128 dimensions, is measured as a
    stress case and not held to it: there any approximate index must visit most of the data for high recall.
    *Provisional (2026-12-04, slice 4 V5):* an index is checkpointed to its file after every build and rebuild, and
    otherwise every 10,000 changes or 60 s with at least one; the file is one per space and entity type, holding
    every graph of its indexes, and the manifest (now format 2) names it with the log position its catch-up starts
    at, so the log is kept from there.
25. **Extensible vector indexing (§5.3, §10).** How far a vector index, and what it means by "near", can be supplied
    as code rather than built in. Three levels, each larger than the last:
    1. *Index plugins.* A vector index kind is a plugin, registered in code, never discovered, as §10 requires. HNSW
       is the first. A plugin only proposes candidates: the engine keeps the pending tail, the exact re-score from
       the rows at the snapshot, the fallback to flat and "k whenever k qualify", so a plugin can cost recall, never
       correctness. Declared by a general `@VectorIndex(kind, metric, params)`, with `@Hnsw` as shorthand.
       *Decided and built (2026-12-01, slice 4 V4):* `VectorIndexPlugin` and `NearestIndex` in
       `knowledge-index-vector`, given to the shard in `ShardSettings`; an index whose kind has no plugin on this
       shard is refused at declaration, and a stored one is searched flat.
    2. *Similarity plugins.* A score mode supplied as code: a name, a direction (higher or lower is better) and a
       deterministic score function, held to §4's rule that the same inputs give the same bits. This is a different
       meaning of "near", not a faster one. An index exact in its own similarity is fast and exact together, but
       only as good as that similarity is at what the embedding meant. *Deferred:* the interface to be designed
       with level 1, built after slice 4's index files (V5).
    3. *Element formats.* Vectors stored natively in a representation other than `float32`, `float16` and `int8`
       (for example integer codes in a tree), which opens `ElementType`, its permanent codes, the stored encoding and
       the IR's vector literal. *Deferred:* until it is needed, an index plugin computes its own representation from
       the stored elements and keeps it in its own structure.
26. **Tree-coded vectors (from `cott-lean`'s mediant tree).** Read a vector as pairs of components, unquotiented
    (`q + i·p`), and address each pair's direction by its path in the iterated-mediant tree, with a scale. That tree
    reaches every coprime ray exactly once, a prefix of the path is a cell of the circle, and neighbouring rays are
    linked (`det = 1`), so a cell's boundary is itself a node and a search can step across it exactly. Gaussian and
    Eisenstein integers carry the idea to the complex line. Two ways it could serve search, both open:
    - **A, embeddings designed for it.** A model trained to produce tree codes, whose similarity *is* tree adjacency,
      which might partition better for classification. That needs level 2 of Q25, and level 3 to store codes natively.
    - **B, a transform of ordinary vectors.** No transform makes tree distance equal geometric distance in general:
      a tree metric satisfies the four-point condition, Euclidean point sets do not, and embedding into trees costs
      distortion growing like log n. What can be exact is search, not distance: the tree's cells give provable bounds
      on geometric distance, a search prunes by them and re-scores what survives, as metric trees do. Per pair of
      components, after a rotation that suits the data (PCA, deterministic linear algebra, not a model), this is a
      product quantiser that needs no training, is deterministic, and refines by prefix.
    The open risk: the tree's cells are even in hyperbolic measure, not in angle, and whether that helps on real
    embeddings is for measurement. *Deferred:* an experiment, not a slice step. Measure recall, nodes visited and
    bytes per vector against `float32` and scalar quantisation, with slice 4's recall harness on embedding-like data,
    as a level-1 plugin.
27. **Row security on changefeeds (§7.2, §12.2).** A feed sends the row after each change. Filtering it by a role's
    policy on that row alone would send a row that comes into view, but never the delete for one that leaves it, so a
    consumer's copy would keep rows it may no longer see. Doing it right needs the row before, or the policy's verdict
    before, carried with each change. *Decided for M6 (2026-12-20, its A-16):* a table whose policy applies to the
    role cannot be subscribed to, and `ADMIN` and the table's owner, who bypass policies, can. *Built so in M6 (W5):*
    the refusal is `AccessDenied`, "row security on feeds is not built". *Open:* how the row
    before reaches the feed (in the log record, or read at the commit's predecessor), and its cost.
28. **Encrypting links (§13).** elektro-Q's TCP transport is plain, and its plans put AEAD on its UDP transport, not
    TLS on TCP. *Decided for M6 (2026-12-20, its G1 and A-8):* no secret crosses a link, since passwords and tokens
    are proved by challenge. *Ruled 2026-12-21 (M6 W6):* one exception: a verifier set over a link, by `setPassword` or
    `createToken`, crosses it once, since the client makes it. With `StoredKey` and one
    observed login an eavesdropper could log in, so until links are encrypted the loopback rule below is what protects
    it. The server listens on UDS and loopback TCP, and refuses any other TCP address unless
    `knowledge.listen.plaintext=true`. *Decided for slice 7 (2026-12-22, its N-14):* links between replicas follow
    the same rule, and need it more, since they carry the whole database. Behind a proxy on the server's own machine
    the server listens on loopback and passes the rule, though the way from the client to the proxy is in clear.
    *Open, for elektro-Q:* TLS or AEAD on TCP, and then whether the engine
    requires it beyond loopback.
29. **Who may create a table (§12.2).** M6's A-4 makes a table's creator its owner, but nothing says who may create
    one. The engine has no schemas to grant `CREATE` on, and a member of an admin role holds `ADMIN`. So if only
    `ADMIN` could create, every table would be an admin's, and ownership would mean nothing apart from `ADMIN`.
    *Decided (2026-12-20, M6 W2, its A-22):* any role may create a table, graph or space, and owns the tables it
    creates. A new table's references name only tables the role sees. *Rejected:* a `CREATE` engine privilege held by
    no role by default.
30. **How a client learns of schema changes (§3.1).** A client keeps the table definitions it has read until it
    changes the schema itself, so another client's change leaves it stale. *Decided for M6 (2026-12-21, its W6):* an
    application calls `ClientEngine.forgetSchema()` after a change made elsewhere. *Open, for a later slice:* the
    catalog's version in each `Began`, so a client notices for itself; a wire change.
31. **Normalising passwords (§12.2).** SCRAM names SASLprep (RFC 4013) for a password before it is salted. M6 salts a
    password's UTF-8 as given, so two spellings of one accented password are two passwords. *Open:* SASLprep, or
    NFKC alone, or as now; changing it later means rehashing at each role's next password change.
32. **What the audit leaves out (§12.2).** M6's A-14 records logins, refusals, changes and privileges' first use in
    `$audit`. *Left open by M6 (2026-12-21):* query `AuditRecord`s do not carry the role yet, and a login to an
    embedded engine with credentials is not recorded.
33. **Transactions left open (§6.3, §7.4).** An open transaction keeps every version its snapshot can read, on every
    table, for as long as it is open. A priority transaction has its age, and a client gone abandons its session's, but
    nothing ends a normal one that a live client forgot, though past X it can no longer commit a write. *Found by
    slice 6 W7 (2026-12-22), by reading the code.* *Open:* end it at X, which would cut off long reads; keep it from
    holding back cleanup past the cap on R and fail its reads with "snapshot too old", as §7.4 designs; or only show
    open transactions to an admin.
34. **Replicating a shard (§8, §11).** *Decided for slice 7 (2026-12-22, its N-1 to N-19), being built:* Raft as
    published, written here; a 3 s lease in the log; one durability level, a majority; the set of replicas fixed while
    the database runs, and formed or repaired by a tool while it is stopped; the client port open on the leader only, so
    that an ordinary TCP proxy finds it; a session kept for 30 s after its link drops; and every wait that replication
    causes logged with its cause. *Rejected:* changing the replicas while running, replicating open transactions,
    acknowledging on the leader's disk alone. *Open:* bounds on commit latency and stream throughput with three
    replicas, once measured; and whether handing over should save the wait for the old lease, which it does not as
    built (W7) and which needs a proof first.

---

## 18. Prior art

- **Postgres:** MVCC, SSI (`SERIALIZABLE`), logical decoding, `synchronous_commit`, row-level security; pgvector;
  Apache AGE.
- **SQL:2023 Part 16 (SQL/PGQ):** property graph queries over tables.
- **CockroachDB:** hybrid logical clocks, maximum clock offset, timestamp cache, closed timestamps, write intents.
- **Spanner:** TrueTime and commit wait; directories as the unit of placement, moved between Paxos groups.
- **CockroachDB global tables:** writes stamped in the future so every replica serves present-time reads.
- **Leases** (Gray & Cheriton): validity that expires instead of being revoked.
- **Schism, Horticulture, Clay:** placement from recorded transactions, declared procedures, and online use.
  **SPAR** and **PowerGraph**'s vertex cut: copies to keep graph neighbourhoods local. **Citus** reference tables.
- **Accord, Calvin:** cross-shard commits decided by timestamp or a fixed order, without two-phase commit.
- **HNSW** (Malkov & Yashunin) and the inner-product-to-nearest-neighbour augmentation (Bachrach et al.).
- **FoundationDB:** deterministic simulation testing. **Jepsen/Elle:** history-based anomaly checking.
- **Megastore** entity groups, **Cloud Datastore** ancestor paths, **Spanner** interleaved tables: hierarchical keys.
- **Bevy, Unity DOTS, flecs:** archetype ECS and systems scheduled by declared component access.
- **P, Ivy, IronFleet:** protocol languages and proved distributed-system implementations.
- **JPA / Jakarta Data:** the object-model interface, without its reflection and proxies. **Twitter Snowflake IDs**
  and ULIDs: time-sortable, coordination-free identifiers.
- **Erlang/OTP, Microsoft Orleans:** shared-nothing actors at scale.
