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
  regardless.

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
- **Trusted clients** (privilege `TRUSTED_CLOCK`) stamp their own snapshot and commit timestamps. The gateway honours
  them if they fall inside the window `[now − X, now + max_offset]`; outside it, the commit is rejected.
- **Untrusted clients** get server-assigned timestamps. They cannot gain precedence by stamping the past.
- A client timestamp is a **lower bound, never a rewrite of history.** If a commit's timestamp is at or below a read
  the server has already served on the same rows, the commit timestamp is pushed above that read (a *timestamp cache*
  per shard). Readers never see the past change under them.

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
  shared key (for example orders by `customer_id`) so related rows sit together and joins stay local.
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
| **M5** | Vectors | Vector type, coefficients, scoring modes, flat index, then HNSW with re-scoring and filtering. Recall measured against flat. |
| **M6** | Auth | Built-in authentication, roles, grants, row-level security across SQL, graph and vector; engine privileges. |
| **M7** | Server | Wire protocol, Java client, streamed micro-commits with changefeeds, priority transactions. |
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

---

## 17. Open questions

Questions marked *provisional* have a default that slice 1 builds on and that is cheap to revisit.

1. **Tentative commit window.** Should a higher-ranked transaction be able to displace a commit within a short
   window, rather than "committed always wins" (§6.4)? That honours ranking more fully, but makes synchronous
   commits take at least that window. *Provisional: committed always wins.*
2. **Defaults for X, R and `max_offset`,** and whether X is per database, per role or per session. *Provisional:
   X = 10 s, R = 5 min (cap 1 h), `max_offset` = 500 ms, per engine.*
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

---

## 18. Prior art

- **Postgres:** MVCC, SSI (`SERIALIZABLE`), logical decoding, `synchronous_commit`, row-level security; pgvector;
  Apache AGE.
- **SQL:2023 Part 16 (SQL/PGQ):** property graph queries over tables.
- **CockroachDB:** hybrid logical clocks, maximum clock offset, timestamp cache, closed timestamps, write intents.
- **Spanner:** TrueTime and commit wait.
- **HNSW** (Malkov & Yashunin) and the inner-product-to-nearest-neighbour augmentation (Bachrach et al.).
- **FoundationDB:** deterministic simulation testing. **Jepsen/Elle:** history-based anomaly checking.
