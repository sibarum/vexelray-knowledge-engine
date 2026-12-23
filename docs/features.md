# Features

What the engine does today, by area. Each section links to the part of [architecture.md](architecture.md) that holds
the design and to the slice plan that built it. What is not built yet is in the [roadmap](roadmap.md).

- [One store](#one-store)
- [Entities and the relational model](#entities-and-the-relational-model)
- [Graph](#graph)
- [Vectors](#vectors)
- [Transactions](#transactions)
- [Authentication and authorisation](#authentication-and-authorisation)
- [Storage](#storage)
- [Deployment: embedded, server and client](#deployment-embedded-server-and-client)
- [Streams: changefeeds and micro-commits](#streams-changefeeds-and-micro-commits)
- [Native image and the ground rules](#native-image-and-the-ground-rules)
- [How it is checked](#how-it-is-checked)

---

## One store

There is one source of truth: the row store and its log. Graph structure and vectors are indexes over rows, kept by the
same transaction as a B-tree. So:

- a row, its index entries, its edges and its vectors change in **one atomic commit**;
- nothing can drift out of step, because there is no second copy;
- a changefeed carries every kind of data, because it is all rows in one log.

Every entity has one **entity ID** (96 bits: timestamp, classifier, generator and sequence). It names the entity as a
row, as a graph node or edge, and as the owner of its embeddings. A transaction knows a new entity's ID before it
commits. Design: [architecture.md §1, §3.4](architecture.md#1-the-central-idea-one-store-everything-else-is-an-index).

## Entities and the relational model

The engine is used like JPA, not JDBC. Types are Java records, and an annotation processor compiles them at build time
into codecs, catalog definitions and typed metamodels (`Person_.name`, `Person_.age`). No reflection is involved.

```java
@Entity
@Index(name = "person_email", on = "email", unique = true)
@Check(name = "adult", expr = "(>= age 18)")
record Person(@Id Ref<Person> id, String name, @Nullable String email, int age,
              @OnDelete(SET_NULL) @Nullable Ref<Team> team) {}
```

| Feature | Notes |
|---|---|
| Column types | `bool`, `int4`, `int8`, `float8`, `decimal`, `text`, `bytes`, `uuid`, `timestamp` (UTC, µs), `id`, `json`, and arrays of each scalar |
| `NOT NULL` | The default for record components; `@Nullable` opts out |
| Secondary indexes | Unique and non-unique, over one or more columns |
| References | `Ref<T>` is a foreign key, with `RESTRICT` (default), `CASCADE` or `SET NULL` on delete |
| Check constraints | Expressions in the plan IR's text form, checked at commit |
| Hierarchies | `@Parent` puts a child under its parent, so a subtree is one range scan (`Query.under`) |
| Extensions | Optional typed facets an entity can gain and lose (`Txn.promote`, `Query.with` and `without`) |
| Schema registration | `Engine.register(schema)` creates or changes tables in one schema transaction, and refuses an incompatible change by naming each difference |
| Online builds | A new index or check on a populated table is built while writes go on |
| Untyped API | Tables, rows and `Ddl` calls without entities, for system code and tests |

Design: [architecture.md §3](architecture.md#3-relational-model). Built in slices
[1](plans/slice-1-single-node-core.md) and [2](plans/slice-2-objects-and-queries.md).

## Graph

Nodes are entities. Edges are either references (`Ref<T>`, many-to-one) or **edge entities** (`@Edge` records with a
`@Source` and a `@Target`, many-to-many, with their own properties). A `@Graph` interface names a graph's node types,
edge types and the references that count as edges.

```java
@Edge record Knows(@Id Ref<Knows> id, @Source @OnDelete(CASCADE) Ref<Person> from,
                   @Target @OnDelete(CASCADE) Ref<Person> to, int since) {}

@Graph(nodes = {Person.class, Team.class}, edges = {Knows.class}, references = {"Person.team"})
interface Org {}
```

- **Hops:** one step along one or more labels, out, in or both (`Query.hop`, `hopIn`; `Expand` in the IR).
- **Bounded reach:** breadth first within a depth range, each node once at its shortest depth (`Query.reach`; `Reach`
  in the IR). A reach is bounded by the query's row limit.
- **Co-location:** an edge can live under its source node, so reading a node's out-edges is one range.
- **Delete rules:** deleting a node follows each reference's `on delete` rule. There are no dangling edges.
- **Planning:** traversals use the adjacency indexes the engine already keeps, and `EXPLAIN` names them.

Design: [architecture.md §4](architecture.md#4-graph-model). Built in [slice 3](plans/slice-3-graph.md).

## Vectors

An `@Embedding` declares one embedding version over an entity type. Vectors are rows under their entity, written in the
same transaction.

```java
@Embedding(key = "doc@v1", of = Chunk.class, from = "text", type = ElementType.FLOAT32, dims = 384,
           indexes = @Hnsw(metric = ScoreMode.COSINE))
interface DocV1 {}
```

| Feature | Notes |
|---|---|
| Element types | `float32`, `float16`, `int8` (with its scale) |
| Scoring modes | `DOT` (direction and length), `COSINE` (direction only), `L2`, `L2_UNIT` (distance between directions) |
| Determinism | Every kernel gives the same bits as one fixed-order reference kernel, on every machine |
| Flat search | Exact, always available, the baseline every index is measured against |
| HNSW | Approximate, one or more per space, each for one metric; `DOT` uses the standard augmentation. Results are re-scored exactly from the rows at the query's snapshot |
| Filtered search | A filter never quietly returns fewer than *k*: the planner pre-filters selective queries |
| Index plugins | HNSW is the first `VectorIndexPlugin`, registered in code. A plugin can cost recall, never correctness |
| Versions | Several versions per space (`doc@v1`, `doc@v2`); synchronous versions are enforced at commit; switching the default is one catalog commit |
| Asynchronous versions | Filled after the entities are written, by the application's own model: `Embedder` takes work, runs the model on the application's thread and sends the vectors back. A vector of text that has changed since is refused |
| Coverage | How far an asynchronous version is filled is always known. A search's audit record gives it, with how many results are stale; `TxnOptions.covering("doc@v2")` waits until everything written before has its vector |
| Durability | HNSW indexes are checkpointed to their own files and caught up from the log after a restart |
| Recall | At least 0.95 against flat search on embedding-like data, held by tests |

Queries: `Nearest` (the *k* best) and `Similarity` (a score usable in filters and sorts), in the typed API and the IR.
Design: [architecture.md §5](architecture.md#5-vector-model). Built in [slice 4](plans/slice-4-vectors.md), and the
asynchronous versions in [slice 6](plans/slice-6-priority-and-embedders.md).

## Transactions

Multi-version concurrency with hybrid-logical-clock (HLC) timestamps. Writes are optimistic: buffered, then validated at
commit.

| Feature | Notes |
|---|---|
| Isolation | `SNAPSHOT` (default) and `READ COMMITTED`, per transaction. Read sets are recorded for `SERIALIZABLE` later |
| Commit modes | Synchronous (returns when durable) or asynchronous (a commit future that reports every failure) |
| Conflicts | A committed version always wins; within a group commit, a fixed ranking picks the winner |
| Deadline X | A write transaction must reach commit within X (10 s) of its snapshot, so none starves |
| Priority transactions | For atomic work that cannot fit in X, with the `COMMIT_PRIORITY` privilege: it claims rows, tables or subtrees as it begins (`TxnOptions.withPriority`), and other writes to them are refused at once as `Claimed`. Bounded in rows, bytes, number and age; an admin sees and can end them |
| Read retention R | Old versions kept 5 min for snapshot reads, and for as long as an open transaction can read them |
| Idempotency keys | A resent commit is applied once and answered with its first outcome |
| Trusted timestamps | Honoured within `[now − X, now + max_offset]`, never rewriting what a read has already seen (the timestamp cache) |
| Read-your-writes | A client's next read never sees below its own last commit |

Design: [architecture.md §6–§8](architecture.md#6-time-versions-and-conflicts). Priority transactions were built in
[slice 6](plans/slice-6-priority-and-embedders.md). The commit protocol is modelled and
proved in [Lean](../proofs/README.md).

## Authentication and authorisation

| Feature | Notes |
|---|---|
| Logins | By password (SCRAM-SHA-256) or token, neither sent over the link. Every client logs in; an embedded engine acts as the owner unless given credentials |
| Roles and grants | Roles, memberships, and grants on tables and columns. A table belongs to the role that created it. What a role may not see answers as absent |
| Row security | Policies written as expressions over the row and the session, enforced under every query, hop and vector search alike |
| Embedding | `EMBED` on a table lets a role write vectors and take embedding work without being able to change the text |
| Privileges | `ADMIN`, `COMMIT_PRIORITY`, `TRUSTED_CLOCK`, `AUDIT_READ` |
| Audit | Logins, changes to roles and grants, uses of privileges, and every priority transaction, stored and readable |

Links are not encrypted yet, so the server refuses TCP beyond loopback unless told to accept it. Design:
[architecture.md §12](architecture.md#12-authentication-and-authorisation). Built in
[slice M6](plans/slice-M6-auth.md).

## Storage

Per shard: a write-ahead log, an in-memory sorted buffer that flushes to immutable sorted segment files, a manifest, and
background merges that also collect old versions. Every file carries a format version and a checksum, and a shard
recovers from its log after a crash. Secondary and graph indexes use the same structure; vector indexes keep their own
files with their own log position. Files, physical time and randomness sit behind interfaces (`FileIO`,
`PhysicalClock`, `Entropy`), which is how the crash tests inject faults. Design:
[architecture.md §9](architecture.md#9-storage-engine-per-shard).

## Deployment: embedded, server and client

The engine runs on [vexelray-runtime](../../vexelray-runtime) daemons: each of the shard's six steps (sequencer, flusher,
compactor, index builder, vector step, coverage) is a daemon parked until work wakes it, so an idle shard does nothing.

| Mode | How |
|---|---|
| Embedded | `KnowledgeEmbedded.start(dir)`: the server and its shard in the application's JVM, over the in-VM transport |
| Server | The `knowledge-server` binary: a server runtime that spawns its shard (as a child process by default) and restarts it if it dies |
| Client | `KnowledgeClient.connect("tcp:host:port", credentials)` (or `uds:<path>`): the same `Engine` interface as embedded |

An application cannot tell a client from the engine in process, except by latency. Over the client a read costs about
0.04 ms more in-VM and 0.07 ms more over loopback TCP. A link that drops is a pause: the server keeps the session for
30 s, and open transactions, cursors and streams go on where they were. If the server itself is restarted, the client
settles each commit whose outcome it missed by its idempotency key, so every commit applies at most once and the caller
learns which. `Engine.run` retries a whole transaction after a conflict or a restart. Design:
[architecture.md §11.0, §13](architecture.md#13-deployment-modes-and-interfaces). Built in
[slice R](plans/slice-R-runtime.md) and [slice 5](plans/slice-5-server.md).

## Streams: changefeeds and micro-commits

- **Changefeeds** (`Engine.feed`): every change committed to the chosen tables after a start timestamp, once each, in
  timestamp order, a commit's changes together, interleaved with watermarks. A feed replays the log kept for the feed
  window, then goes live with no gap or repeat at the seam.
- **Streamed micro-commits** (`Engine.stream`): small independent commits, pipelined without waiting for each outcome,
  each with an idempotency key. Up to 1,000 in flight per session. New IDs come from blocks the session leases, so an
  insert needs no round trip. One stream reaches about 64,000–76,000 one-row commits/s in process, 35,000–49,000 through
  the client in-VM and 15,000–18,000 over loopback TCP.

Design: [architecture.md §7.2, §11.4](architecture.md#72-streamed-micro-commits-fast-progressive-commit).

## Native image and the ground rules

- Pure Java 25, JDK-only core.
- No reflection, `Class.forName`, `ServiceLoader` or proxies in main code; codecs are generated at compile time.
- Every deployable builds with GraalVM `native-image` and **empty** reachability config. The server, acceptance and
  client binaries are built and run natively by `mvn -Pnative verify`.
- Libraries own no threads. Long-running work is an object with a step method, hosted by a daemon.

An architecture-guard module enforces these, and each guard is shown red on a planted violation.

## How it is checked

- **Proofs:** a Lean 4 model of the commit protocol, with safety, liveness, clock, changefeed, read-your-writes, claim
  and coverage proofs, and no `sorry`. The Java sequencer and feed are checked against the model by differential tests.
  See [proofs/](../proofs/README.md).
- **Crash suites:** faults injected into file operations through a fault-injecting `FileIO`, and real kills of native binaries mid-write.
- **Anomaly suites:** concurrent workloads checked by history checkers for lost updates and inconsistent snapshots.
- **Fuzzers:** query, graph and vector fuzzers check every plan against naive evaluators, under churn and across
  restarts.
- **Recall:** every approximate vector index measured against flat search.
- **Three ways round:** the suites run on stepped objects, on daemons, and through a client over a link.

More in [building.md](building.md#tests).
