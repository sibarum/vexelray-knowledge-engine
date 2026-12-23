# Building, running and testing

## Requirements

- **JDK 25**, and **GraalVM for JDK 25** for native builds.
- **Maven 3.9.**
- These sibling checkouts, each installed to the local Maven repository with `mvn install`, in this order:
  1. `vexelray-build`: the `identify` and `isolate` goals every module runs;
  2. `intrabuf`: compile-time serialization, used for the wire protocol;
  3. `atchung`: the typed bus, and `elektroq`, the wire between runtimes;
  4. `vexelray-runtime`: the daemons and runtimes the engine runs on.

A change that spans repositories needs the dependency installed again before this build sees it.

## Build

```
mvn verify              # every module's tests and the architecture guards
mvn -Pnative verify     # also builds the server, acceptance and client binaries natively, and runs them
```

The native binaries land in `knowledge-workload/target/`: `knowledge-server`, `knowledge-workload` (the acceptance
workload) and `knowledge-client-workload`. `knowledge-auth/target/knowledge-auth-check` runs the crypto's known-answer
checks (M6, W0).

## Running

**Embedded,** in the application's JVM. The shard's files are in `dir`, created if missing:

```java
try (Engine engine = KnowledgeEmbedded.start(Path.of("data"))) {
    engine.register(ModelSchema.INSTANCE);
    ...
}
```

**As a server.** One binary holds every runtime: the server runtime spawns the shard-replica runtime as a child
process (the same binary with `--runtime=shard`) and restarts it up to three times if it fails.

```
knowledge-server --knowledge.dir=data --accept.clients.address=tcp:127.0.0.1:7400 --init-admin=admin
```

Every client logs in, so a server that accepts them needs an admin first: `--init-admin=<name>`, given once, makes one
from a password read from the console or stdin. Links are not encrypted, so any TCP address beyond loopback is refused
unless `--knowledge.listen.plaintext=true` accepts that.

`--spawn.shard.in=same` runs the shard in the server's JVM instead of a child process. Addresses are
`tcp:<host>:<port>`, `uds:<path>` or `local:<name>` (in-VM).

**As a client:**

```java
try (Engine engine = KnowledgeClient.connect("tcp:127.0.0.1:7400", Credentials.password("admin", password))) {
    ...
}
```

`Credentials.token(...)` logs in by token. `KnowledgeEmbedded.start` and `KnowledgeClient.connect` answer the same
`Engine`, so an application moves between the two by changing that one call.

## Modules

Maven, groupId `dev.vexelray.knowledge`. Dependencies point strictly downward, and an architecture guard enforces it.
The full table is [architecture.md §14](architecture.md#14-module-layout).

**Libraries:** no threads, no runtime.

| Module | Contents |
|---|---|
| `knowledge-api` | Value and column types, definitions, `Engine` and `Txn`, the plan IR, the typed `Query` API, entity annotations, SPIs |
| `knowledge-encoding` | Order-preserving keys, the row codec, varints, checksummed framing |
| `knowledge-time` | The hybrid logical clock, timestamps, the timestamp cache |
| `knowledge-raft` | The replication core: elections and log replication, as a function of its inputs. Not used by the engine yet |
| `knowledge-auth` | Authentication's mechanisms at both ends: SCRAM-SHA-256 over the JDK's SHA-256, HMAC and PBKDF2, checked against published vectors. From M6's W4, the one module that names `java.security` |
| `knowledge-storage` | `FileIO`, the log, memtable, segments, manifest, flush, merge and GC, recovery |
| `knowledge-index` | The index SPI and the B-tree secondary index |
| `knowledge-index-vector` | Scoring kernels, flat search, HNSW, the vector-index plugin interface, index files |
| `knowledge-expr` | Typing and evaluation of IR expressions; the IR's codec and text form (`IrText`) |
| `knowledge-query` | Analyser, planner, access paths, `EXPLAIN` |
| `knowledge-exec` | Executor, fetch plans, audit records |
| `knowledge-txn` | Catalog, transactions, the commit sequencer, idempotency, registration, online builds, feeds |
| `knowledge-shard` | One shard assembled from the above, as stepped objects |
| `knowledge-processor` | The annotation processor: codecs, metamodels, schemas. Compile time only |
| `knowledge-testkit` | Fault-injecting files, a manual clock, a simulated network, history checkers, and the shared suites. Test use only |

**Daemons and wire:** on `vexelray-runtime`.

| Module | Contents |
|---|---|
| `knowledge-shard-runtime` | The shard's step daemons, `Sessions`, `Feeds`, status |
| `knowledge-shard-replica` | The shard-replica runtime's entry |
| `knowledge-wire` | The protocol's intrabuf records |
| `knowledge-client` | The client runtime and `ClientEngine`; it names no server code |
| `knowledge-acceptance` | The acceptance workloads as daemons |
| `knowledge-vouch` | Vouches to the runtime's processor for `Txn`, `Rel` and `QueryResult` on `@Local` topics. Compile time only, on the processor path; in no binary |

**Deployables and checks:**

| Module | Contents |
|---|---|
| `knowledge-embedded` | `KnowledgeEmbedded`: a server and its client in one JVM |
| `knowledge-server` | The server runtime and its entry |
| `knowledge-workload` | The native binaries and their tests |
| `knowledge-architecture` | Architecture guards: layering, no reflection, no threads in libraries, wire record compatibility |

## Tests

| Suite | What it checks |
|---|---|
| Unit tests | Each module, deterministic: manual clock, in-memory or fault-injecting files |
| Crash suite | Recovery after faults injected into the file layer, and real kills of the native binary mid-write |
| Anomaly suite | Concurrent workloads checked by history checkers: no lost updates, no inconsistent snapshots |
| Integrity suite | References, checks, edges and vectors stay consistent under crashes and concurrency |
| Query, graph and vector fuzzers | Every plan against a naive evaluator; HNSW for visibility and recall |
| Recall | Every approximate vector index against flat search |
| Feed checker | Changefeeds against the log: every change once, in order, watermarks final |
| Lost links | Links cut at random under streams and transactions: every commit applied exactly once |
| Native | The acceptance workload, the server and the client binaries, with empty reachability config; the crypto's known answers |

The shared suites run three ways: on stepped objects, on daemons, and through a client over a link (in-VM, and one
over loopback TCP).

## Proofs

[proofs/](../proofs/README.md) is a Lean 4 + Mathlib Lake project, outside the Maven build: an executable model of the
commit protocol, with its safety, liveness, clock, changefeed, read-your-writes, claim and coverage proofs. A protocol
change is proved there before it is built. From `proofs/`:

```
lake exe cache get
lake build
lake env lean AxiomCheck.lean    # no sorry, only the standard axioms
```

The Java sequencer and feed are checked against the model by `DifferentialTest`, which needs the Lean toolchain and so
is opt-in:

```
mvn verify -pl knowledge-txn -Dtest=DifferentialTest "-Dknowledge.lean=<absolute path to proofs/>"
```

## Contributing rules

The rules that are easy to break are in [CLAUDE.md](../CLAUDE.md): no reflection or runtime discovery, libraries own
no threads, the outside world behind interfaces, every file format versioned and checksummed, and open questions
decided by the author in [architecture.md §17](architecture.md#17-open-questions). Work happens on `develop`; `main`
is for releases.
