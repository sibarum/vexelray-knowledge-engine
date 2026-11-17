# VexelRay Knowledge Engine — Architecture

Status: **agreed design, 2026-11-17.** Decisions are stated as decisions; anything still undecided is in §17 *Open
questions*, not hidden in the prose. Work starts with [Slice 1: the single-node core](plans/slice-1-single-node-core.md).
The runtime the engine is built on is planned in `vexelray-runtime`'s
[docs/plans/clean-slate.md](../../vexelray-runtime/docs/plans/clean-slate.md).

The Knowledge Engine is a pure-Java, distributed database that holds **relational**, **graph** and **vector** data
behind one transaction model. It draws on Postgres and its extensions (pgvector, Apache AGE, logical decoding)
for ideas, but integrates them into the core instead of bolting them on.

---

## 0. Ground rules

| Rule | Consequence |
|---|---|
| **Pure Java, JDK-only core** (Java 25, like the rest of the stack). | No native libraries in the engine. Native code is allowed only behind an optional, replaceable module. |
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
- **One replication and change stream.** Remote indexes, replicas and client changefeeds all consume the same log (§11).

Data that exists *only* in the graph (free-standing nodes and edges) is still stored as rows, in system tables (§4.2).
So the rule has no exceptions.

---

## 2. Glossary

| Term | Meaning |
|---|---|
| **Daemon** | A `vexelray-runtime` `@Daemon`: one thread, a mailbox, alive for its runtime's life, parked until told what to do. Fixed at compile time. Talks only by messages. |
| **Runtime** | A compiled set of daemons plus the host process that owns its main thread. The unit of deployment and of multiplicity: more shards means more runtimes, never more daemons in one. |
| **HLC timestamp** | Hybrid logical clock value: physical time plus a logical counter. Totally ordered. Every version and commit has one. |
| **Snapshot** | The HLC timestamp a transaction reads at. It sees every commit at or below it, and nothing above. |
| **Deadline X** | Maximum lifetime of a normal write transaction, from snapshot to commit arrival. Configurable. |
| **Read retention R** | How long old versions are kept for read-only snapshots. Configurable, separate from X. |
| **Shard** | A partition of one table (horizontal distribution). Has a leader and replicas. |
| **Index node** | A node that hosts particular indexes for a table and serves queries on them (vertical distribution). |
| **Watermark** | "This node has applied every commit at or below T." Published by every log consumer. |
| **Gateway** | The node a client talks to. Plans, routes, merges, and keeps the client's clock in sync. |
| **Trusted client** | A client holding the `TRUSTED_CLOCK` privilege. Its timestamps are honoured within bounds (§6.2). |

---

## 3. Relational model

- **Tables, columns, types, rows**, with primary keys, foreign keys, unique and check constraints.
- **Row identity is the primary key.** Every table has one; a table declared without one gets a hidden `$rowid`
  (`int8`, engine-assigned). Storage, indexes, the log and graph nodes all refer to a row by its table and primary
  key. Changing a primary key is a delete and an insert.
- **Built-in types (MVP):** `bool`, `int2/4/8`, `float4/8`, `decimal`, `text`, `bytes`, `uuid`, `date`, `time`,
  `timestamp(tz)`, `interval`, `json` (stored binary), arrays of scalars, and `vector(elem, dims)` (§5).
- **Type extension.** Custom types are a later extension point. Their codecs must be compile-time generated or
  hand-written, the same as built-ins.

### 3.1 Query language

**SQL, a defined subset, extended rather than replaced.** Tooling, drivers and people's existing knowledge outweigh
the benefit of a new language.

**Direction under discussion (§17 Q11):** the query language becomes the same language as the protocol DSL (§16.1),
built on Pontif and Cardinal. Schemas are structs (§3.2), filters are refinement types the compiler has proved, and
multi-dispatch on typed signatures picks joins and access paths, so much of the planner is dispatch resolution.
Queries travel as Cardinal IR, which is isomorphic to its service descriptor: the server re-proves a client's query
with its own notary instead of trusting it, and the IR is the plan the audit records (§11.5). Pontif already has the
pieces in design or partly built: conductors, MVCC state, KEYED indexes and stream queries. SQL would then return, if
at all, as a compatibility layer. Slice 1 is below the language either way; the decision is needed before slice 2.

- **Graph:** SQL/PGQ (SQL:2023) property graphs. `CREATE PROPERTY GRAPH` maps tables to nodes and edges, and
  `GRAPH_TABLE(g MATCH ... COLUMNS ...)` queries them inside ordinary SQL (§4).
- **Vectors:** distance and similarity operators plus `ORDER BY ... LIMIT k` nearest-neighbour search, in the style of
  pgvector, with explicit scoring modes (§5.2).
- **Parser:** hand-written recursive descent. No parser generator that relies on reflection.
- **Pipeline:** parse → analyse (names, types, privileges) → logical plan → physical plan → execute. Plans are plain
  data, so they can be shown, recorded and shipped between nodes (§11.5).

Example:

```sql
SELECT p.name, r.title, vec_score(d.embedding, :q, 'cosine') AS score
FROM GRAPH_TABLE (org
       MATCH (p IS person)-[a IS authored]->(r IS report)
       WHERE p.team = 'research'
       COLUMNS (p.name, r.id AS report_id, r.title)) AS g
JOIN report_doc d ON d.report_id = g.report_id
ORDER BY score DESC
LIMIT 10;
```

### 3.2 Entities

One primitive, `@Entity`, covers relational rows, ECS game state and knowledge-base nodes:

```java
@Entity
record Ship(Position position, Velocity velocity, Hull hull) {}
```

- **An `@Entity` type is a table, an entity is a row, and its fields are columns.** ECS calls the columns
  components; the API doesn't, so the word "component" keeps its `vexelray-runtime` meaning (`@Component`, an actor
  in the tick). An entity is data, never a daemon: anything with a thread is a daemon or a job, anything with an id
  is data.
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

An entity type can declare a **parent**: its primary key then begins with its parent's key, as in Megastore's
entity groups, Cloud Datastore's ancestor paths and Spanner's interleaved tables.

```
(customer 42)                     root
(customer 42, order 7)            child
(customer 42, order 7, line 3)    grandchild
```

- **Parent lookup** drops the last key part, with no index. **Child and subtree lookup** is one range scan, because
  the order-preserving key encoding places every descendant contiguously after its parent and nothing else in that
  range.
- **A subtree lives on one shard** when the table is sharded by root key, so a transaction confined to one subtree
  never needs a cross-shard protocol. This is §11.2's co-sharding made structural.
- **Proofs are easier on a tree:** one parent per node and no cycles, so traversals terminate, properties hold by
  induction over subtrees (aggregates, invariants, access granted at a node covering everything below), cascading
  delete is one range, and every entity has exactly one path.
- **Moving an entity to a new parent changes its key**: a delete and re-insert of its whole subtree. Hierarchy is for
  stable parents (an order belongs to its customer forever); relationships that change are graph edges (§4).

The same entity can be in a hierarchy and in any number of graphs. Both are opt-in, per relationship. A game's scene
hierarchy is this tree: a transform system walks subtrees in key order, which is also the order it wants memory in.

---

## 4. Graph model

### 4.1 Graphs over tables

A **property graph** is a named definition over existing tables:

- **Node tables:** any table. Each row is a node; its columns are its properties; the label defaults to the table name.
- **Edge tables:** any table with at least two foreign keys, or a self-referencing one. Each row is an edge from the
  row referenced by its source key to the row referenced by its destination key. The edge row's own columns are the
  edge's properties.
- **FK edges:** a plain foreign key column can also be declared as an edge, with no edge table and no properties.

A row can appear in any number of graphs. Defining a graph creates **adjacency indexes** (out-edges and in-edges per
node, by edge label). Those are ordinary indexes, maintained in the writing transaction, so the graph can never be
out of step with the rows.

### 4.2 Free-standing nodes and edges

Nodes and edges that do not correspond to an application row live in system tables owned by the graph
(`<graph>.$node`, `<graph>.$edge`) with typed property columns. An edge may connect any mix of table-backed and free
nodes. Because they are rows, they get MVCC, logging, replication and permissions for free.

### 4.3 Cascading rules

- **Update a row:** its node's properties change in the same transaction (they are the same data).
- **Update an edge row's foreign keys:** the adjacency index moves the edge in the same transaction.
- **Delete a node row that has edges:** governed by a per-graph rule, either `RESTRICT` (default, the delete fails) or
  `CASCADE` (edges that are free-standing or FK-derived are removed). Edge *tables* follow their own FK rules.

### 4.4 Traversal and security

Every hop of a traversal is a row access and is checked against row-level security (§12.2). An edge whose far node
the user cannot see is treated as absent, never followed. Traversals that cross shards are possible but cost a
network round trip per hop. §11.2 covers co-location to avoid that.

---

## 5. Vector model

### 5.1 Storage

`vector(elem, dims)` is a column type. Every value in a column (and therefore in any index over it) has the same
element type and dimension count.

- **Element types (MVP):** `float32`, `float16`, `int8`. `binary` (1 bit per dimension) later.
- **Stored denormalised:** the raw vector *v* exactly as written.
- **Coefficient:** the engine computes and stores *c* = 1/‖*v*‖ on every write, so *c*·*v* is the unit vector.
  A zero vector stores *c* = 0 and is excluded from cosine scoring.
- **Quantised types:** an `int8` vector also carries its quantisation scale. The coefficient is computed from the
  dequantised values so scoring modes mean the same thing for every element type.

### 5.2 Scoring modes

The query chooses how length counts. The executor derives every mode from the same stored data:

| Mode | Formula | Behaviour |
|---|---|---|
| `dot` | *a*·*b* | Direction **and** length: a longer vector in the same direction scores higher. |
| `cosine` | (*a*·*b*)·*cₐ*·*c_b* | Direction only: length ignored. |
| `l2` | ‖*a* − *b*‖ | Euclidean distance. |
| `l2_unit` | ‖*cₐa* − *c_bb*‖ | Distance between directions. Ranks identically to `cosine`. |

### 5.3 Indexes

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

### 5.4 Embeddings address entities; keys identify them

A knowledge base is entities as rows, connected as graph nodes and edges, and found by embedding. An embedding is a
component an entity gains by promotion (§3.2), which must supply the actual vector. Re-embedding with a new model is
a second extension beside the first, matching §5.1's one element type and dimension count per index (§5.5).

**The primary key stays the identity.** Embeddings move when the model changes and are not unique, so an identity
built on them would break every edge that points at it. Embeddings are how entities are *addressed*:

- **Entity resolution:** a new mention is matched to its nearest existing entity; above a cosine threshold it links
  to it, below it becomes a new entity. The coefficient (§5.1) is what makes the threshold length-independent while
  `dot` ranking stays available.
- **Traversal steered by meaning:** start at the entities nearest a query, follow edges, and rank neighbours by
  similarity at each hop. This is one query in one transaction model, not a vector store and a graph database
  joined by hand.
- **Edges carry embeddings too:** an edge row (§4.1) can have its own vector, so relationships are searchable by
  meaning as well as entities.

Updating a fact, its edges and its embedding is one commit, so text and vector never disagree. That holds for every
*synchronous* embedding version; §5.5 covers versions filled in afterwards.

### 5.5 Embedding versions and upgrades

A semantic index has **several embedding versions live at once**, and a new one is filled **asynchronously** while the
others keep serving.

- **A version is an embedding space:** model, model version, element type, dimension count and any preprocessing,
  under a name (`doc.embedding@v2`). Each version is its own vector column (a declared extension, §3.2) with its own
  indexes. Vectors from different spaces are not comparable, so the space is part of the type: a query names one
  version (or gets the default), its query vector carries that version's name, and a mismatch is refused.
- **Declared sources.** A version declares the columns it is computed from (and, if any, the edges). A change to a
  source column makes that row's vector in that version **stale**, and each vector records the row version it was
  computed from. Deriving the sources from the code instead of declaring them is close to `vexelray-runtime`'s Q21.
- **Synchronous or asynchronous, per version.** A synchronous version must be supplied in the writing transaction,
  which fails without it; §5.4's "one commit" guarantee is about these. An asynchronous version is filled by an
  **embedder**: a client that tails the changefeed (§11.4), computes vectors and writes them back as low-priority
  streamed micro-commits (§7.2). The engine runs no models.
- **Stale writes are refused by the ordinary rules.** An embedder's write reads the source row and writes the vector
  in one transaction, so if the row was edited meanwhile the write conflicts (§6.4) and the row is queued again. A
  vector never lands on text it was not computed from.
- **Coverage.** Each asynchronous version publishes a **coverage watermark**: the timestamp up to which every row has a
  current vector. It is separate from the index's applied watermark (§10), which says only that the log has been
  applied. A query on a version at snapshot *T* waits for coverage ≥ *T*, like a remote index (§11.3), or with a hint
  accepts partial results, which then report their coverage. (§17 Q16.)
- **Life cycle:** `building` (backfill from a snapshot, then tailing the changefeed) → `active` → `default` →
  `retired` → dropped. Making a version the default is one catalog commit at a timestamp, so every query before it
  sees the old default and every query after sees the new one. A retired version is dropped once no snapshot inside
  the retention window R (§7.4) can still read it.
- **Per-version settings.** Thresholds such as entity resolution's (§5.4) and HNSW parameters are set per version,
  because similarity distributions differ between models. The audit (§11.5) records the version every vector query
  used.
- **Cost.** Each live version stores its own vectors and indexes, so an upgrade temporarily needs the storage of both.
  The backfill runs at a throttled rate as low-priority work, so it does not starve foreground writes.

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
- **A read at T waits for the applied watermark, not the clock.** A batch can be stamped and still waiting for its
  log force, so a read served at T once the clock passes T could miss it and then see it appear beneath. A read at T
  is served only when everything stamped at or below T has been applied. This holds on a single node, not only for
  remote indexes (§11.3).

### 6.3 The deadline rule

A normal write transaction must arrive at the server, ready to commit, before **snapshot + X**.

- The **client** predicts arrival from the synchronised clock and measured latency, and **aborts locally** if it
  cannot make the deadline. Long write transactions never reach the server.
- The **server** enforces the same rule, because clients can be buggy or untrusted.
- Consequences: no write transaction starves (none lives long enough to), and versions older than about
  `now − max(X, R)` can be garbage-collected promptly. Postgres's classic problem of one long transaction blocking
  cleanup cannot happen on the normal write path.

Work that cannot fit in X uses one of the other write paths (§7).

### 6.4 Conflict detection and ranking

Writes are optimistic: a transaction buffers its writes and sends them with its commit. At commit, the row's shard
leader checks each written row for a version committed after the transaction's snapshot.

1. **A committed version always wins.** If a conflicting commit is already durable, the arriving transaction loses.
   Acknowledged commits are never revoked.
2. **Among commits pending in the same validation batch** (group commit), the winner is chosen by rank:
   1. `COMMIT_PRIORITY` holder (§7.3) over anyone without it;
   2. newer snapshot over older (rewards short transactions);
   3. earlier commit timestamp over later;
   4. trusted client over untrusted;
   5. lowest transaction id, as a deterministic final tiebreak.
3. **The loser aborts** with a conflict error naming the rows involved. Retrying is the client's job: the engine only
   retries automatically when the whole transaction is a single statement it can re-run itself.

**Progress is for the system, not each client.** The deadline bounds how long a transaction lives, not how often
its client must retry. A client whose transactions take longer from snapshot to arrival than a competitor's can lose
every round, for any X ≥ 2 ticks (proved, §16.1). Ranking can't fix this, because a competitor in an earlier batch wins
by rule 1 whatever the rank. The proposed fix is escalation: after a few conflicts, a retry first places write
intents on its write set, like a priority transaction (§7.3) but bounded by X (§17 Q14).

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

### 7.3 Priority transaction

For work that must be atomic but cannot fit in X. Requires the `COMMIT_PRIORITY` privilege, granted by an admin.
It is **pessimistic**, so nothing already acknowledged is ever revoked:

- It **claims its write set up front** by placing write intents (locks) on the rows or key ranges it will change.
- Normal transactions that write a claimed row **fail immediately** at write time with a clear error, instead of
  losing later at commit.
- It is exempt from X, and holds back version cleanup for its duration. Its age and pinned versions are visible to
  admins.
- A **lock budget** per transaction (rows, ranges, or bytes) stops one batch from freezing a whole table. Exceeding it
  aborts the transaction.
- Two priority transactions that conflict fall back to the ranking in §6.4.

### 7.4 Read-only snapshot

Reads at a fixed timestamp, never conflicts, and may run on any replica whose watermark has reached it. Old versions
are retained for **R**, with a hard cap; a query older than that fails with a "snapshot too old" error.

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
- **Durability levels (configurable per database):** local log flush, quorum flush (default for sync).

---

## 9. Storage engine (per shard)

- **Write-ahead log:** the single ordered record of commits for a shard, and the unit of replication.
- **Version store:** log-structured, an in-memory sorted buffer that flushes to immutable sorted segment files,
  merged in the background. Keys are `(table, row key, commit timestamp descending)`, which makes "newest version at
  or below *S*" one seek. Version GC happens during merges, using the horizon from §6.3 and §7.4.
- **Secondary and graph indexes:** the same structure, keyed by index key plus primary key, versioned like rows.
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
- `scan(predicate, snapshot)` → primary keys plus optional scores.
- `cost(predicate)`: estimate for the planner.
- `watermark()`: highest timestamp fully applied.
- `rebuild(source)`: rebuild from the row store.

An index is maintained in one of two ways, decided by placement, not by its kind:

- **Local:** on the same node as its rows, updated inside the writing transaction.
- **Remote:** on an index node (vertical distribution), fed by the shard's change stream and serving reads only at
  timestamps its watermark has reached (§11.3).

Plugins are never discovered reflectively. Under `vexelray-runtime` the registry is `All<IndexPlugin>`, contributed
by starters and generated by its processor; until then (slice 1) it is explicit code in the shard assembly.

---

## 11. Distribution

### 11.0 Runtimes and daemons

The engine is **a network of portable daemons**. Every long-lived part (shard leader, log writer, index applier,
changefeed pump, gateway router, clock sync) is a `@Daemon` from `vexelray-runtime`, fixed at compile time. Daemons are
grouped into a few **runtime kinds**, each a compiled set of daemons. The runtime side of this (daemons, lifecycle
hooks, portability rules, spawning) is specified in `vexelray-runtime`'s `docs/plans/clean-slate.md` §2.4 to §2.7.

| Runtime kind | Daemons (indicative) |
|---|---|
| **Gateway** | Planner and router, scatter-gather, auth, clock sync, audit. Its listener is a `@Source`/`@Destination` per client connection. |
| **Shard replica** | Log writer, Raft, conflict validation and ranking, version store, local indexes, changefeed. Its *started* hook opens and replays the log; *stopping* flushes. |
| **Index node** | Log consumer, remote index applier, watermark, query serving. |
| **Server** | Spawns and watches the other runtimes on a machine (`knowledge-server`); placement. |

- **Libraries own no threads.** The engine's logic (storage, transactions, indexes) is plain libraries whose
  long-running work is step-driven objects. A daemon hosts them; in tests a driver thread does. That is what lets
  slice 1 be built before the runtime is ready.

- **Multiplicity comes from runtimes, not instances.** A machine holding eight shard replicas runs eight shard-replica
  runtimes. A runtime spawns another runtime and connects to it over elektro-Q: the in-VM transport when they share a
  process, uds or tcp across processes and machines.
- **Embedded mode** is a runtime spawned in the host application's JVM, which spawns the others there, all linked over
  the in-VM transport. A cluster is the same runtimes spread out. No daemon's code differs between the two.
- **Portable means correct over the wire.** Every message is an intrabuf record (§13); every ask has a deadline;
  every state change carries an idempotency key; a daemon assumes its peer can vanish. What a daemon receives by
  injection is either portable or declared local to its runtime (the storage files, the clock), and the processor
  enforces the split.
- **Granularity follows from it.** Each daemon is a thread, so a shard is a coarse unit (tens per machine, not
  thousands). Finer key ranges inside a shard are data handled by that shard's daemons, never more daemons.
- **Tooling:** ottermate and the Inspector attach to any runtime by its diagnostics link, and through discovery to the
  whole network.

### 11.1 Shards and replication

Each table is split into shards by key range or hash. Each shard's log is replicated by **Raft** to its replicas; the
leader orders commits and runs conflict validation. A single-node deployment is one shard per table with no replicas.

### 11.2 Horizontal distribution (big data)

A query on a horizontally sharded table is a scatter-gather run by the gateway:

- **Filters and aggregates:** each shard computes a partial result; the gateway merges.
- **Vector search:** each shard returns its local top *k*; the gateway merges to a global top *k*.
- **Joins:** shuffled between nodes when the two sides are sharded differently. Tables can be **co-sharded** on a
  shared key (for example orders by `customer_id`) so related rows sit together and joins stay local. A hierarchy
  (§3.3) sharded by root key is co-sharded by construction.
- **Graph traversal:** each cross-shard hop is a round trip. Co-sharding graph neighbourhoods is the main remedy.

### 11.3 Vertical distribution (SLA routing)

Particular indexes are placed on dedicated index nodes, and the planner routes queries using them there. Writes are
not slowed by distributed commit:

1. The row's shard leader commits atomically to its log, the source of truth.
2. Index nodes consume that log and apply changes in timestamp order, publishing a watermark (a *closed timestamp*).
3. A query at snapshot *T* sent to an index node waits until its watermark ≥ *T*, then answers.

"Always in sync" therefore means **never observed out of sync**: results are exact at their timestamp.

### 11.4 Changefeeds

The log, exposed as a subscription: committed row changes in timestamp order, plus watermarks. One mechanism feeds
remote indexes, read replicas, client streams (§7.2), and external consumers.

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

### 12.2 Authorisation: internal

- **Roles and grants** on databases, schemas, tables, columns, graphs and indexes.
- **Row-level security** policies, enforced at row access, so they cover SQL scans, graph hops (§4.4) and vector
  results (§5.3) alike.
- **Engine privileges:** `TRUSTED_CLOCK` (§6.2), `COMMIT_PRIORITY` (§7.3), `READ_UNCOMMITTED`, `AUDIT_READ`, and
  cluster administration.
- Every privilege check and every use of `TRUSTED_CLOCK` or `COMMIT_PRIORITY` is recordable in the audit log.

---

## 13. Deployment modes and interfaces

| Mode | Shape |
|---|---|
| **Embedded** | Runtimes spawned inside the application's JVM, linked over the in-VM transport. No network. |
| **Server** | One process running a gateway, a shard replica and its indexes; clients connect over the network. |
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
- **Compatibility:** JDBC driver and/or the Postgres wire protocol, for existing tools. Later; see §17.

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
| `knowledge-sql` / `knowledge-exec` | Parser, analyser, planner; executor including scatter-gather. | Slice 2 on |
| `knowledge-auth` | Users, roles, grants, row-level security, built-in authenticator. | Later |
| `knowledge-raft` | Log replication. | Later |

**Daemons and wire** (depend on `vexelray-runtime`): `knowledge-shard-runtime`, `knowledge-gateway`,
`knowledge-index-node`, `knowledge-wire` (intrabuf messages), `knowledge-client`.

**Deployables and checks:** `knowledge-embedded`, `knowledge-server`, `knowledge-acceptance` (native workload
binaries), `knowledge-architecture` (guards, test scope).

---

## 15. Milestones

The **MVP is M0–M7**: a complete single-node engine, embedded and server, with the full transaction model.
Distribution (M8+) is designed in throughout but switched on afterwards. Milestones are delivered in slices, each
with its own plan in `docs/plans/`:

| Slice | Milestones | Plan |
|---|---|---|
| **1** | M0–M2: the single-node core, as libraries | [slice-1-single-node-core.md](plans/slice-1-single-node-core.md) |
| **R** | The shard hosted by `vexelray-runtime` daemons (the runtime's R6), as soon as the runtime reaches R3 to R5 | To write when the runtime is ready |
| **2** | M3, plus foreign keys, check constraints, online index builds | To write after slice 1 |

| # | Milestone | Done when |
|---|---|---|
| **M0** | Skeleton | Modules build; architecture test enforces layering; a trivial binary builds with `native-image` in CI. |
| **M1** | Storage | Log, version store, crash recovery, tables with typed rows, primary-key and B-tree access. Crash tests, including killing the native binary mid-write. |
| **M2** | Transactions | HLC, snapshot isolation, deadline X, conflict ranking, sync and async commits, idempotency keys, read tracking. Concurrency tests check for anomalies. |
| **M3** | SQL | Parser, planner, executor for the defined subset; `EXPLAIN` and audit records. |
| **M4** | Graph | `CREATE PROPERTY GRAPH`, adjacency indexes, free nodes and edges, `GRAPH_TABLE ... MATCH`, cascade rules. |
| **M5** | Vectors | Vector type, coefficients, scoring modes, flat index, then HNSW with re-scoring and filtering. Recall measured against flat. Several embedding versions per semantic index, synchronous versions, default switch (§5.5). |
| **M6** | Auth | Built-in authentication, roles, grants, row-level security across SQL, graph and vector; engine privileges. |
| **M7** | Server | Wire protocol, Java client, streamed micro-commits with changefeeds, priority transactions. Asynchronous embedding versions: embedders, backfill, coverage watermark (§5.5). |
| **M8** | Replication | Raft per shard, quorum commits, follower reads by watermark. |
| **M9** | Horizontal | Sharding, scatter-gather, co-sharding, distributed `SERIALIZABLE`. |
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

Protocols are proved before they are built. `vexelray-lean-proofs` holds an executable Lean model of the single-node
commit protocol (`VexelrayProofs/Knowledge/`). It proves that the log is in timestamp order, reads are stable and
repeatable, there are no lost updates, committed always wins, a batch is deterministic, and resending is safe. It
also proves the clock bounds: the round-trip offset bound, safe deadline prediction, the HLC's lead, and the
Lundelius–Lynch lower bound. It found four flaws by counterexample. Three are fixed in §6.2: reads waiting only for
the clock (`clock_wait_not_enough`), trusted stamps below the clock (`honour_past_hides_write`), and the trusted
window's precedence (`window_admits_advantage`, fixed by `clamped_advantage`). The fourth, per-client starvation
(`starvation`), is documented in §6.4 with a proposed fix (Q14).

- **The model is an oracle.** Its definitions are computable, so the Java sequencer and anomaly tests run the same
  histories through both and compare.
- **Deadlock is refused, not timed out.** Daemons can only deadlock through a cycle of blocking asks; the runtime's
  processor already has the graph and can refuse such a cycle at compile time. Priority transactions claim keys in
  one fixed order, which a Lean proof can show admits no cycle.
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
3. **Delete cascade default for graph nodes** (`RESTRICT` vs `CASCADE`, §4.3).
4. **Postgres wire compatibility.** Worth the cost for tool support, or JDBC only?
5. **Free-node property typing.** Fixed typed columns per graph, or a `json` property bag?
6. **Vector API under native-image.** Verify support; decide whether SIMD is in the MVP.
7. **Shard split and rebalancing policy** (automatic by size and load, or manual).
8. **Untrusted clients and streaming.** May untrusted clients use streamed micro-commits, and with what limits?
9. **Intrabuf on disk.** Use intrabuf for log and segment records (§9), or a hand-written format there and intrabuf
   only on the wire? Depends on how its compatibility modes hold up over many releases of stored data.
   *Provisional: hand-written formats in slice 1.*
10. **Runtime spawning.** In-VM, child process, or both; one binary or one per runtime kind; how a child's failure
    reaches its parent. Owned by `vexelray-runtime` as its Q12, Q13 and Q14.
11. **The query language and the protocol DSL (§3.1, §16.1).** One language for queries and protocols, built on
    Pontif and Cardinal, with proofs as build output, or SQL as planned? If the former: does SQL return as a
    compatibility layer for JDBC and Postgres-wire tools, and where does the timeline construct live? Needed before
    slice 2.
12. **A columnar memory layout.** SIMD systems over entities (§3.2) want struct-of-arrays columns; the durable store
    is rows. A columnar in-memory table for hot data, with the row store beneath for durability, is the likely
    shape. Slice 1's interfaces should not assume rows all the way up.
13. **Determinism of SIMD arithmetic** for vector scoring (§5.3) and entity systems (lockstep and rollback netcode
    need the same bits on every machine): integer or fixed-point accumulation, or a fixed float reduction order?
14. **Per-client starvation (§6.4).** Escalate a repeatedly conflicting retry to a short pessimistic transaction
    with write intents? After how many conflicts, and does it need a privilege?
15. **Embedders (§5.5).** External clients only, or an engine-hosted runtime kind that runs models? *Provisional:
    external clients on the changefeed; the engine runs no models.*
16. **Queries on a partly covered embedding version (§5.5).** Wait for coverage, return partial results with their
    coverage, or fall back to the default version? *Provisional: wait, with a hint to accept partial results.*

---

## 18. Prior art

- **Postgres:** MVCC, SSI (`SERIALIZABLE`), logical decoding, `synchronous_commit`, row-level security; pgvector;
  Apache AGE.
- **SQL:2023 Part 16 (SQL/PGQ):** property graph queries over tables.
- **CockroachDB:** hybrid logical clocks, maximum clock offset, timestamp cache, closed timestamps, write intents.
- **Spanner:** TrueTime and commit wait.
- **HNSW** (Malkov & Yashunin) and the inner-product-to-nearest-neighbour augmentation (Bachrach et al.).
- **FoundationDB:** deterministic simulation testing. **Jepsen/Elle:** history-based anomaly checking.
- **Megastore** entity groups, **Cloud Datastore** ancestor paths, **Spanner** interleaved tables: hierarchical keys.
- **Bevy, Unity DOTS, flecs:** archetype ECS and systems scheduled by declared component access.
- **P, Ivy, IronFleet:** protocol languages and proved distributed-system implementations.
- **Erlang/OTP, Microsoft Orleans:** shared-nothing actors at scale.
