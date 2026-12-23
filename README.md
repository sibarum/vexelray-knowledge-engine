# VexelRay Knowledge Engine

A pure-Java database for **relational**, **graph** and **vector** data behind one transaction model. Graph structure
and vectors are indexes over rows, so a row and everything built from it change in one atomic commit. It is used like
JPA rather than JDBC, builds natively with no reflection, and runs embedded, as a server, and later as a cluster.

## Key features

- **One store, one commit.** Rows, indexes, edges and embeddings live in one MVCC row store and its log. Nothing
  drifts out of sync, because there is no second copy.
- **Typed objects, not SQL strings.** Java records with `@Entity`, `@Edge` and `@Embedding`, compiled at build time
  into codecs and metamodels. References are foreign keys, with checks, hierarchies and extensions.
- **Graph.** Edge entities, `@Graph` declarations, hops and bounded breadth-first reach, planned over adjacency indexes.
- **Vectors.** `float32`, `float16` and `int8` embeddings; dot, cosine and L2 scoring with bit-identical results on
  every machine; flat search and HNSW; several embedding versions per space.
- **Queries that mix all three.** Filter, join, group, traverse and rank by meaning in one query, at one snapshot.
- **Real transactions.** Hybrid-logical-clock snapshots, optimistic commits with conflict ranking, a deadline that
  stops long transactions starving, priority transactions for work that cannot meet it, idempotent retries, synchronous
  or asynchronous commits.
- **Secured by row.** Roles, grants and row policies hold for queries, graph hops and vector search alike.
- **Embedded or remote, same API.** `KnowledgeEmbedded.start(dir)` or `KnowledgeClient.connect(address, credentials)`. A
  dropped link is a pause: open transactions go on once it is back.
- **Streams.** Changefeeds with watermarks, and pipelined micro-commits for bulk and sync-heavy work.
- **Native-image first.** Every deployable builds with GraalVM `native-image` and empty reachability config.
- **Proved, then built.** The commit protocol is modelled and proved in Lean 4, and the Java is tested against the model.

## A taste

```java
// package org: the processor generates Person_, Knows_, Org_ and OrgSchema from these
@Entity record Person(@Id Ref<Person> id, String name, int age) {}
@Edge   record Knows(@Id Ref<Knows> id, @Source Ref<Person> from, @Target Ref<Person> to) {}
@Graph(nodes = Person.class, edges = Knows.class) interface Org {}

try (Engine engine = KnowledgeEmbedded.start(Path.of("data"))) {
    engine.register(OrgSchema.INSTANCE);

    try (Txn t = engine.begin(TxnOptions.snapshot())) {
        Ref<Person> ada = t.newRef(Person_.TYPE);              // the ID is known before commit
        t.put(new Person(ada, "Ada", 36));
        t.commit(CommitOptions.sync());
    }

    try (Txn t = engine.begin(TxnOptions.snapshot())) {
        // everyone within three hops of Ada, either way
        Result<Person> near = t.query(Query.from(Person_.TYPE).where(Person_.name.eq("Ada"))
                .reach(Org_.knows, Rel.Direction.BOTH, 1, 3).distinct());
    }
}
```

More in [Queries](docs/queries.md).

## Status

The single-node engine, the MVP, is built: storage, transactions, entities, queries, graph, vectors, the server, the
client, embedded mode, authentication and authorisation, priority transactions and asynchronous embeddings. Replication
and sharding follow. See the [roadmap](docs/roadmap.md) for those, and for what the MVP leaves out.

| Slice | What | |
|---|---|---|
| 1 | Storage, transactions, indexes | ✅ |
| 2 | Entities, references, the plan IR, planner and executor | ✅ |
| 3 | Graph | ✅ |
| 4 | Vectors | ✅ |
| R | The shard on `vexelray-runtime` daemons | ✅ |
| 5 | Server, client, embedded, changefeeds, micro-commits | ✅ |
| M6 | Authentication, roles, grants, row security | ✅ |
| 6 | Priority transactions and asynchronous embeddings | ✅ |
| M8–M11 | Replication, sharding, index nodes, external auth | Next |

## Documentation

| Document | What it covers |
|---|---|
| [Features](docs/features.md) | What the engine does today, area by area |
| [Queries](docs/queries.md) | The typed query API and the plan IR, with SQL equivalents |
| [Roadmap](docs/roadmap.md) | Status, what is next, and planned features |
| [Building, running and testing](docs/building.md) | Requirements, build commands, deployment, modules, test suites, proofs |
| [Architecture](docs/architecture.md) | The full design and decision record, with open questions |
| [Slice plans](docs/plans/) | How each slice was planned and built, and what it left for later |
| [Proofs](proofs/README.md) | The Lean model of the commit protocol and what is proved |

## Build

JDK 25 and Maven 3.9, with the sibling checkouts `vexelray-build`, `intrabuf`, `atchung` and `vexelray-runtime`
installed first. Details in [building.md](docs/building.md).

```
mvn verify              # tests and architecture guards
mvn -Pnative verify     # also builds and runs the native binaries
```
