# Roadmap

Where the engine stands and what comes next. Milestones are defined in
[architecture.md §15](architecture.md#15-milestones); each slice has its own plan in [plans/](plans/), with its
decisions, its work order and what it left for later. Open design questions are in
[architecture.md §17](architecture.md#17-open-questions).

The **MVP is M0–M7**, a single-node engine, embedded and as a server, and it is **built (2026-12-22)**. What it closes
without is in [architecture.md §15](architecture.md#15-milestones) and listed below. Distribution (M8 on) is designed in
throughout, and switched on afterwards.

## Status

| Slice | Milestones | What | Status |
|---|---|---|---|
| [1](plans/slice-1-single-node-core.md) | M0–M2 | Storage, transactions, indexes, the Java API | ✅ Done |
| [2](plans/slice-2-objects-and-queries.md) | M3 | Entities, references, checks, hierarchies, the plan IR, planner and executor | ✅ Done |
| [3](plans/slice-3-graph.md) | M4 | Edge entities, graph declarations, hops and bounded reach | ✅ Done |
| [4](plans/slice-4-vectors.md) | M5 | Embedding versions, scoring modes, flat search and HNSW | ✅ Done |
| [R](plans/slice-R-runtime.md) | — | The shard on `vexelray-runtime` daemons; the server runtime | ✅ Done |
| [5](plans/slice-5-server.md) | M7, first half | The wire, sessions, the client, embedded mode, changefeeds, micro-commits | ✅ Done |
| [6](plans/slice-6-priority-and-embedders.md) | M7, second half | Priority transactions, asynchronous embedding versions | ✅ Done |
| [M6](plans/slice-M6-auth.md) | M6 | Authentication and authorisation | ✅ Done |

## Next: distribution

M8 is planned as [slice 7](plans/slice-7-replication.md), drafted 2026-12-22. Its decisions are ruled, and its proof,
file formats and replication core are done. Three servers replicate and fail over, a session outlives a dropped link, and
clients find the new leader by themselves (W7), or through a TCP proxy (W8; tried with HAProxy, not yet with nginx). Next
are reads by followers (W9).

| # | Milestone | What |
|---|---|---|
| **M8** | Replication | Raft per shard, quorum commits, failover, follower reads by watermark, trailing closed timestamps, sessions that outlive a dropped link |
| **M9** | Horizontal | Placement units and their directory, ownership handoff, the gateway, scatter-gather, cross-shard commits, `SERIALIZABLE` across shards |
| **M10** | Vertical | Index nodes fed from the log, routing and planner hints |
| **M11** | External auth | LDAP, Active Directory, OIDC/SAML single sign-on, PAM |

The rule that limits distribution: **never worse than a single shard**
([§11.1.3](architecture.md#1113-the-limiting-principle-never-worse-than-a-single-shard)).

## Planned features without a slice yet

| Area | Item |
|---|---|
| Transactions | `SERIALIZABLE` (read sets are already recorded) and `READ UNCOMMITTED` |
| Transactions | Escalating a repeatedly conflicting client to a short pessimistic transaction (§17 Q14); its claims are built |
| Transactions | An end to transactions left open, which hold back version cleanup (§17 Q33) |
| Transactions | A client clock synchronised with the server, so a client aborts locally at the deadline (§6.2, §6.3) |
| Transactions | The engine retrying a single statement by itself after a conflict (§6.4) |
| Transactions | Commits larger than one log record (16 MiB), if migrations need them; a log format change |
| Types | `int2`, `float4`, `date`, `time`, `timestamptz`, `interval`; binary (1-bit) vectors; custom types |
| Queries | Typed grouping and tuple results; planner statistics; subqueries |
| Queries | Explicit "snapshot too old" for snapshot reads past the retention R |
| Graph | Shortest paths, path enumeration, pattern matching (SQL/PGQ `GRAPH_TABLE`) (§17 Q22) |
| Graph | One traversal step across several node types (§17 Q23); cheaper batched adjacency reads |
| Vectors | Similarity plugins and native element formats (§17 Q25, levels 2 and 3) |
| Vectors | SIMD kernels, held to the fixed reduction order (§17 Q6, Q13) |
| Vectors | Index builds and checkpoints in bounded pieces; streamed index files |
| Vectors | Dropping a retired embedding version automatically; marking an entity as not embeddable |
| Vectors | Saving how far an asynchronous version is covered, so a restart need not read every entity again |
| Storage | A cache of decoded blocks, with a size; range scans that skip segments (slice 6 §6.11) |
| Storage | Compaction that removes a dropped table's data |
| Storage | A columnar in-memory layout for hot data (§17 Q12) |
| Operations | Progress of online index builds; stored audit records |
| Compatibility | JDBC and/or the Postgres wire protocol (§17 Q4) |
| Diagnostics | Splitting `vexelray-gui`'s automation port out, so `ottermate` and the Inspector can attach to the engine |

## Experiments

Ideas measured outside the slices, recorded in [experiments/](experiments/) and [plans/idea-dual-lattice.md](plans/idea-dual-lattice.md):

- **Dual-lattice and E8 vector codecs:** measured in 2 to 8 dimensions and on GloVe; parked in favour of HNSW.
- **Tree-coded vectors** (§17 Q26): an index-plugin experiment with the recall harness, not started.
