# VexelRay Knowledge Engine

A pure-Java, distributed database for **relational**, **graph** and **vector** data behind one transaction model.
Native-image first, no reflection. Graph structure and vectors are indexes over rows, so a row and every structure
built from it change in one atomic commit. Built as a network of portable daemons on `vexelray-runtime`.

- [docs/architecture.md](docs/architecture.md): the design and the decision record.
- [docs/plans/slice-1-single-node-core.md](docs/plans/slice-1-single-node-core.md): the first slice, done.
- [docs/plans/slice-2-objects-and-queries.md](docs/plans/slice-2-objects-and-queries.md): the second slice, done.
- [docs/plans/slice-3-graph.md](docs/plans/slice-3-graph.md): the third slice, the graph, done.
- [docs/plans/slice-4-vectors.md](docs/plans/slice-4-vectors.md): the fourth slice, vectors, done.
- [docs/plans/slice-R-runtime.md](docs/plans/slice-R-runtime.md): slice R, the shard on `vexelray-runtime` daemons, done.
- [docs/plans/slice-5-server.md](docs/plans/slice-5-server.md): slice 5, the server and its client, built; its latency bounds wait for the author.
- [proofs/](proofs/README.md): Lean proofs of the commit protocol and clock bounds, and an executable model of it.

## Status

Slice 1, the single-node core, is done: typed tables in an MVCC row store with a write-ahead log, flush and
compaction with GC; hybrid-timestamp transactions with the full conflict model (ranking, the deadline, idempotency,
trusted timestamps, the timestamp cache); secondary indexes and unique constraints; a programmatic Java API. The
sequencer is checked line for line against the Lean model, and crash, anomaly and kill tests cover the rest, also as
a native binary. See the [slice plan](docs/plans/slice-1-single-node-core.md) for what was built and what was left.

Slice 2, objects and queries, is done: `@Entity` records compiled by an annotation processor into codecs and
metamodels, with typed references (foreign keys with `RESTRICT`, `CASCADE` and `SET NULL`), check constraints,
hierarchies and extensions; `decimal`, arrays and `json`; schema registration with compatibility checks; online
index and check builds; and queries as a plan IR (decided: the IR is the contract), analysed, planned with access
paths and run with joins, aggregates, fetch plans, `EXPLAIN` and audit records. A query fuzzer checks every plan
against a naive evaluator, and the workload with entities runs as a native binary. See the
[slice plan](docs/plans/slice-2-objects-and-queries.md).

Slice 3, the graph, is done. `@Edge` records are entities with a source and
a target, optionally co-located under their source; `@Graph` interfaces declare graphs over node types, edge types
and references, compiled into typed metamodels and kept in the catalog. Queries gain `Expand` (one hop along one or
more labels, out, in or both), `Reach` (breadth first within a depth range, each node once at its shortest depth,
bounded by `query.maxRows` visited nodes) and `Distinct`, planned with adjacency paths over the indexes the engine
already keeps and shown in `EXPLAIN`; typed queries traverse too (`Query.hop`, `hopIn`, `reach` and `distinct` along
generated edge labels). A graph fuzzer checks every traversal plan, under slice 2's operators too, against a naive
evaluator; the integrity and crash suites cover edges; and the workload's graph half runs as a native binary, through
the kill test. See the [slice plan](docs/plans/slice-3-graph.md).

Slice 4, vectors, is done. `@Embedding` declares embedding versions over entity types, in `float32`, `float16` or
`int8`. Vectors are rows under their entity, written in the same transactions. Synchronous versions are enforced at
commit, and switching the default is one catalog commit. Four scoring modes give the same bits as a fixed-order
reference kernel. `Nearest` and `Similarity` are in the IR and the typed API, searched flat or by HNSW indexes. The
indexes are kept current from the commits, versioned by snapshot, checkpointed to files and caught up from the log.
A vector fuzzer checks every flat path exactly, and every HNSW path for visibility and recall, under churn, at old
snapshots and across restarts. The workload's vector half runs as a native binary, through the kill test. See the
[slice plan](docs/plans/slice-4-vectors.md).

Slice R, the shard on `vexelray-runtime`, is done. Each of the shard's five steps runs on a daemon, parked until work
queued for it wakes it, so an idle shard does nothing. With a 100 µs frame, a lone commit is within 0.1 ms of the
polling test driver. A server runtime spawns the shard-replica runtime in its JVM or as a child process, restarts it
if it dies, and hears its status. The slice 1–4 suites pass again on daemons. The acceptance binary runs natively in
both placements, and the kill test kills its child shard three times and finds every acknowledged row. See the
[slice plan](docs/plans/slice-R-runtime.md).

Slice 5, the server and its client, is built. An application calls `KnowledgeClient.connect(address)` for a server
over TCP or UDS, or `KnowledgeEmbedded.start(dir)` for the engine in its own JVM, and gets the same `Engine` either
way. Each session lives on the shard's runtime. A lost link loses nothing: a commit whose outcome it took is settled
by its idempotency key. Streamed micro-commits run as fast as 16 threads in process, and changefeeds replay the log
kept for a window, then go live, with no gap at the seam. Over the client, a read costs about 0.04 ms more in-VM and
0.07 ms more over loopback TCP. The slice 1–4 suites pass a third time through the client. A client binary runs the
workload natively against the server binary, and a client killed mid-commit leaves every acknowledged row. See the
[slice plan](docs/plans/slice-5-server.md).

## Build

JDK 25 (GraalVM for `-Pnative`) and Maven 3.9. Since slice R, also these sibling checkouts installed to the local
repository first, each with `mvn install`: `vexelray-build` (the `identify` and `isolate` goals every module runs),
`intrabuf`, `atchung` and `vexelray-runtime`.

```
mvn verify              # every module's tests and the architecture guards
mvn -Pnative verify     # also builds the acceptance binaries and the server natively, and runs them
mvn verify -pl knowledge-txn -Dtest=DifferentialTest "-Dknowledge.lean=<absolute path to proofs/>"   # against the Lean model
```
