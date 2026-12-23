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

**A client whose link drops** has 30 s to come back to its session (`--knowledge.session.resume=30s`; `0s` ends each
session with its link). Until then the session holds what it had open: claims, snapshots, and its place among its role's
`sessions.max`.

**As a cluster** (slice 7, being built: followers do not answer reads yet). Each server runs one replica. While
they are stopped, one directory is formed, copied to every machine, and each copy is given its number:

```
knowledge-server --replicas=form --knowledge.dir=data --members=1,2,3 --new      # without --new: from a store that exists
knowledge-server --replicas=adopt --knowledge.dir=data --self=2                  # on each machine, with its own number
```

Each is then started with a key of 32 characters or more, the same in all of them, and the addresses of those with a
lower number. This is the third:

```
knowledge-server --knowledge.dir=data --accept.clients.address=tcp:127.0.0.1:7403 \
    --knowledge.replica.key.file=replicas.key --accept.peers.address=tcp:127.0.0.1:7503 \
    --connect.below.addresses=tcp:127.0.0.1:7501,tcp:127.0.0.1:7502
```

The first admin is made as for one server, by giving any of them, or all, a `knowledge.auth.init.file`: the name on its
first line, the password on its second.

Only the server whose replica leads accepts clients. Give a client every address, split on commas: it tries them in turn
until one accepts, now and whenever it loses its link. When a leader is lost, calls wait for a few seconds until another
one leads. What was open on the old one is lost, and `Engine.run` begins it again.

```java
KnowledgeClient.connect("tcp:a:7400,tcp:b:7400,tcp:c:7400", Credentials.password("admin", password))
```

**Behind a proxy,** a client is given the proxy's address alone. Any that passes TCP through will do. It needs to know
nothing of the database: only the leader's port accepts, so whichever server it can connect to is the right one.

- **[HAProxy](proxy/haproxy.cfg)** checks each server twice a second. Ten kills of the leader behind it cost pauses of 2.8
  to 4.5 s.
- **[nginx](proxy/nginx.conf)** tries one server after another for each connection. This configuration has not been tried
  with nginx yet. `max_fails=0` matters: without it, nginx leaves a server alone for 10 s after a refusal, and those that
  do not lead refuse all the time.
- **Let a link be idle for more than 10 s,** since both ends send something every 10 s. If the proxy closes them sooner,
  sessions carry on, and the server's log says what is closing its links.
- **The way from the client to the proxy is not encrypted.** A server on the proxy's own machine listens on loopback, so
  it starts without `knowledge.listen.plaintext`, even if the proxy takes clients from anywhere.
- **Replicas do not go through it:** each reaches the others at their own addresses.

**To restart the server that leads,** first hand its lead over, as a role with `ADMIN`:
`engine.replicas().handOver(0)` gives it to the replica furthest along, or to the one whose number is given.
`engine.replicas().list()` says which leads, and how far behind the others are.

**To replace a disk,** stop every replica. Run `--replicas=show` on the directories that are left, and `form` on the one
furthest along, with the others' lines as `--of=`. Copy and `adopt` as above. It says what is missing if it cannot be
sure that nothing acknowledged is lost. A server whose directory was emptied refuses to start, and says this.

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
| `knowledge-raft` | The replication core: elections and log replication, as a function of its inputs |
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
| `knowledge-shard-runtime` | The shard's step daemons, `Replicator`, `Sessions`, `Feeds`, status |
| `knowledge-shard-replica` | The shard-replica runtime's entry |
| `knowledge-wire` | The protocol's intrabuf records |
| `knowledge-client` | The client runtime and `ClientEngine`; it names no server code |
| `knowledge-acceptance` | The acceptance workloads as daemons |
| `knowledge-vouch` | Vouches to the runtime's processor for `Txn`, `Rel` and `QueryResult` on `@Local` topics. Compile time only, on the processor path; in no binary |

**Deployables and checks:**

| Module | Contents |
|---|---|
| `knowledge-embedded` | `KnowledgeEmbedded`: a server and its client in one JVM |
| `knowledge-server` | The server runtime and its entry, and the tool that forms replicas |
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
| Lost links | Links cut at any byte under streams, transactions and cursors: all go on, and nothing is done twice. The same with sessions that end with their link: every commit applied exactly once |
| Native | The acceptance workload, the server and the client binaries, with empty reachability config; the crypto's known answers |

The shared suites run four ways: on stepped objects, on daemons, on three replicas, and through a client over a link
(in-VM, and one over loopback TCP).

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
