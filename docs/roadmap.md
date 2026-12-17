# Roadmap

Where the engine stands and what comes next. Milestones are defined in
[architecture.md §15](architecture.md#15-milestones); each slice has its own plan in [plans/](plans/), with its
decisions, its work order and what it left for later. Open design questions are in
[architecture.md §17](architecture.md#17-open-questions).

The **MVP is M0–M7**: a complete single-node engine, embedded and as a server, with the full transaction model.
Distribution (M8 on) is designed in throughout, and switched on afterwards.

## Status

| Slice | Milestones | What | Status |
|---|---|---|---|
| [1](plans/slice-1-single-node-core.md) | M0–M2 | Storage, transactions, indexes, the Java API | ✅ Done |
| [2](plans/slice-2-objects-and-queries.md) | M3 | Entities, references, checks, hierarchies, the plan IR, planner and executor | ✅ Done |
| [3](plans/slice-3-graph.md) | M4 | Edge entities, graph declarations, hops and bounded reach | ✅ Done |
| [4](plans/slice-4-vectors.md) | M5 | Embedding versions, scoring modes, flat search and HNSW | ✅ Done |
| [R](plans/slice-R-runtime.md) | — | The shard on `vexelray-runtime` daemons; the server runtime | ✅ Done |
| [5](plans/slice-5-server.md) | M7, first half | The wire, sessions, the client, embedded mode, changefeeds, micro-commits | ✅ Built; latency bounds still to be set |
| 6 | M7, second half | Priority transactions, asynchronous embedding versions | Not planned yet |
| — | M6 | Authentication and authorisation | Not planned yet |

## Next: finishing the MVP

**Slice 5 wrap-up**
- Set the latency bounds (slice 5's C-16) from the measured numbers.
- Gaps G7–G9 in `vexelray-runtime`, found while building slice 5.

**M6: authentication and authorisation** ([architecture.md §12](architecture.md#12-authentication-and-authorisation))
- An authenticator SPI, with built-in users (salted password hashes) and API tokens.
- Roles and grants on databases, tables, columns, graphs and indexes.
- Row-level security enforced at row access, so it covers queries, graph hops and vector results alike.
- Engine privileges: `TRUSTED_CLOCK`, `COMMIT_PRIORITY`, `READ_UNCOMMITTED`, `AUDIT_READ`, administration.
- Until M6 every session is untrusted: a client's claim to either privilege is refused.

**Slice 6: the rest of M7** (with or after M6)
- **Priority transactions** ([§7.3](architecture.md#73-priority-transaction)): pessimistic write intents claimed up
  front, exempt from the deadline X, with a lock budget. A commit protocol change, so proved in Lean first.
- **Asynchronous embedding versions** ([§5.5](architecture.md#55-embedding-versions-and-upgrades)): external embedders
  that read the changefeed and write vectors back with micro-commits; stale-refusing conditional writes; a coverage
  watermark per version.

## After the MVP: distribution

| # | Milestone | What |
|---|---|---|
| **M8** | Replication | Raft per shard, quorum commits, follower reads by watermark, closed timestamps trailing and leading |
| **M9** | Horizontal | Placement units and their directory, ownership handoff, the gateway, scatter-gather, cross-shard commits, `SERIALIZABLE` across shards |
| **M10** | Vertical | Index nodes fed from the log, routing and planner hints |
| **M11** | External auth | LDAP, Active Directory, OIDC/SAML single sign-on, PAM |

The rule that limits distribution: **never worse than a single shard**
([§11.1.3](architecture.md#1113-the-limiting-principle-never-worse-than-a-single-shard)).

## Planned features without a slice yet

| Area | Item |
|---|---|
| Transactions | `SERIALIZABLE` (read sets are already recorded) and `READ UNCOMMITTED` |
| Transactions | Escalating a repeatedly conflicting client to a short pessimistic transaction (§17 Q14) |
| Types | `int2`, `float4`, `date`, `time`, `timestamptz`, `interval`; binary (1-bit) vectors; custom types |
| Queries | Typed grouping and tuple results; planner statistics; subqueries |
| Queries | Explicit "snapshot too old" for snapshot reads past the retention R |
| Graph | Shortest paths, path enumeration, pattern matching (SQL/PGQ `GRAPH_TABLE`) (§17 Q22) |
| Graph | One traversal step across several node types (§17 Q23); cheaper batched adjacency reads |
| Vectors | Similarity plugins and native element formats (§17 Q25, levels 2 and 3) |
| Vectors | SIMD kernels, held to the fixed reduction order (§17 Q6, Q13) |
| Vectors | Index builds and checkpoints in bounded pieces; streamed index files |
| Storage | Compaction that removes a dropped table's data; cleanup of expired idempotency keys |
| Storage | A columnar in-memory layout for hot data (§17 Q12) |
| Operations | Progress of online index builds; stored audit records |
| Compatibility | JDBC and/or the Postgres wire protocol (§17 Q4) |
| Diagnostics | Splitting `vexelray-gui`'s automation port out, so `ottermate` and the Inspector can attach to the engine |

## Experiments

Ideas measured outside the slices, recorded in [experiments/](experiments/) and [plans/idea-dual-lattice.md](plans/idea-dual-lattice.md):

- **Dual-lattice and E8 vector codecs:** measured in 2 to 8 dimensions and on GloVe; parked in favour of HNSW.
- **Tree-coded vectors** (§17 Q26): an index-plugin experiment with the recall harness, not started.
