# Slice 1: the single-node core

Status: **done** (2026-11-28): S0 to S7, and §1 holds in full. What was left for later is in §13. Planned 2026-11-17. This is the first slice of [architecture.md](../architecture.md), turned into
work: what is built, the decisions taken for it, the order to build it in, and how each step is shown to be done.

The slice is the engine's foundation: typed tables in an MVCC row store with a write-ahead log, hybrid-timestamp
transactions with the full conflict model, and secondary indexes maintained inside the writing transaction. It is
architecture.md's M0, M1 and M2, on one node with no network.

It deliberately does **not** wait for `vexelray-runtime`. The engine's logic is plain libraries that own no threads
(§3), so the runtime can host them as daemons later (architecture.md §11.0) without rewriting them.

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards (§9), each shown red on a
   planted violation when it was written.
2. **Native.** `mvn -Pnative verify` builds `knowledge-acceptance` with **empty** reachability config, and its
   workload passes as a native binary.
3. **Crash safety.** The randomized crash suite (§8.2) passes thousands of seeded runs: every acknowledged commit
   survives, no partial commit is ever visible, and recovered state is a prefix of commit order. The native binary
   also survives being killed mid-workload (`Process.destroyForcibly`) and verifies on restart.
4. **Isolation.** The anomaly suite (§8.3) shows no lost updates and no inconsistent snapshots under `SNAPSHOT`, and
   demonstrates (as a passing test that documents it) that write skew is possible under `SNAPSHOT`.
5. **The conflict model.** Each ranking tier, the deadline rule, the timestamp cache, trusted-clock windows and
   idempotent retries have deterministic tests (§8.1).

---

## 2. Scope

**In:**

- Tables with typed columns, `NOT NULL`, and unique and non-unique secondary indexes. Every row is identified by an
  engine-assigned **entity ID** (architecture.md §3.4); a natural key is a unique index.
- Types: `bool`, `int4`, `int8`, `float8`, `text`, `bytes`, `uuid`, `timestamp` (UTC microseconds), `id`.
- The entity ID and its generator.
- The catalog as system tables (everything is a row, architecture.md §1). DDL: create table (with its indexes), drop
  table, add a nullable column.
- Point reads, primary-key range scans and index scans, at a snapshot.
- Transactions: `SNAPSHOT` (default) and `READ COMMITTED`; read-set recording for `SERIALIZABLE` later.
- The commit pipeline: validation, ranking (architecture.md §6.4), group commit, durable or asynchronous
  acknowledgement, the deadline X, idempotency keys, trusted and untrusted timestamps, the timestamp cache.
- Storage: write-ahead log, memtable, immutable segment files, manifest, flush, merge with version GC, recovery.
- A programmatic Java API (§6). No query language yet.

**Out, and where it goes:**

| Not in slice 1 | Where |
|---|---|
| The typed object model (`@Entity`, `Ref<T>`, the processor) and queries | Slice 2 (architecture.md M3) |
| Edges and vector sets | Graph and vector slices. Both are rows over this core: references, edge entities, and vectors stored as child rows. |
| Foreign keys and check constraints | Slice 2. FK checks race with deletes under MVCC and want the read-set machinery exercised first. |
| Online `CREATE INDEX` on a populated table | Slice 2. It is the same catch-up-from-the-log pattern remote indexes need (architecture.md §11.3). |
| `SERIALIZABLE` validation, `READ UNCOMMITTED` | Later. Read sets are recorded from the start. |
| Priority transactions, streamed micro-commits, changefeeds | With the server slice: they need privileges and a wire. |
| `decimal`, `json`, arrays | Later slices. The row format reserves type tags for them. |
| Graph, vectors, auth, wire, replication, sharding | Later slices. |
| `vexelray-runtime` daemons | When the runtime reaches R3 to R5 (its `docs/plans/clean-slate.md` §4.1, R6). |

---

## 3. Rules that hold for the whole slice

- **Libraries own no threads.** No module outside `knowledge-testkit` constructs a `Thread`, an executor or a timer.
  Work that runs over time (the commit sequencer, the flusher, the compactor) is an object with a step method that
  something else calls. In tests the testkit's `LocalDriver` calls them on plain threads; later each becomes a
  `@Daemon`. Reads are safe from any thread.
- **No reflection, no runtime discovery.** No `java.lang.reflect`, `Class.forName`, `ServiceLoader`, proxies or
  serialization frameworks. Codecs are hand-written. Guarded by constant pool (§9).
- **Everything that touches the outside is an interface:** the file system (`FileIO`), physical time (`PhysicalClock`)
  and randomness (`Entropy`). That is what makes the crash and anomaly suites deterministic and seeded.
- **Every file format is versioned and checksummed** from the first byte written.

---

## 4. Decisions taken for this slice

These settle architecture.md's open questions where the slice needs an answer. Each is a default that is easy to
revisit, and the doc says so where it matters.

| Question | Decision for slice 1 |
|---|---|
| Committed wins, or a tentative window? (arch. Q1) | **Committed always wins.** No tentative window. |
| X, R, `max_offset` (arch. Q2) | **X = 10 s, R = 5 min (hard cap 1 h), `max_offset` = 500 ms.** Per engine, configurable. Per-role or per-session X is later. |
| Intrabuf on disk? (arch. Q9) | **Not yet.** Log and segment formats are hand-written, versioned binary. Revisit when the wire uses intrabuf and its compatibility modes have a track record. |
| Idempotency window | **10 min**, configurable. Decided keys, refusals included, are rows of the system table `$idempotency`, written in the same force as their batch, so deduplication survives a restart within the window, and outlives the log segments a flush deletes. A refusal is answered only after that force, like a commit. (Changed in S5: "keys are logged" did not survive S4 deleting flushed log segments.) |
| When a read at T may be served | Only when the **applied watermark** has reached T: every commit stamped at or below T is applied, including batches stamped but still waiting for their log force. Waiting for the clock alone is not enough (Lean counterexample `clock_wait_not_enough`, architecture.md §6.2). A snapshot above the clock therefore waits too, bounded by `max_offset`. **Narrowed 2026-12-22:** a read waits only for the commits in flight that write what it reads (architecture.md §6.2, slice 6 plan §6.9). |
| Trusted commit stamps | A proposed stamp only ever moves a commit later: every commit timestamp is above the clock. For ranking it counts as `max(stamp, now − δ)`, δ = `max_offset` (architecture.md §6.2). |
| Per-client starvation | Not addressed in slice 1 beyond reporting conflicts; the escalation fix is architecture.md §17 Q14. A test documents the starving execution. |
| Entity ID layout (arch. Q17) | **96 bits: 48-bit millisecond timestamp, 16-bit classifier, 16-bit generator, 16-bit sequence**, widenable to 128 by zero-padding (architecture.md §3.4). `Id` holds the 128-bit form in two `long`s; the encoding writes 12 bytes and rejects nonzero padding. The classifier is the table's catalog id. |
| ID generators (arch. Q18) | **One generator per shard**, its id fixed in the shard's `$generator` row, written when the shard is created (no lease registry on one node). It reserves 10 s of timestamps ahead in that row, renewed in the sequencer's forces when less than 5 s is left, and on recovery resumes above the last reservation, so no ID is issued twice, including one handed to a transaction that aborted. (S5: a row rather than a bare log record, so it outlives flushed log segments; each reservation is written strictly above the last row version.) |
| Restart and the timestamp cache | A read served before a restart was at most `max_offset` ahead of physical time then. A shard that existed before **waits out `max_offset`** on open, as CockroachDB does, so everything it stamps afterwards is above every read served before; a new shard does not wait. (Decided in S5: raising the cache's floor instead put the HLC `max_offset` ahead of physical time after every restart, and trusted reads near the clock were refused.) |
| Hierarchies | In scope for keys only: the encoding guarantees the prefix property (§7.1). Declaring parents in DDL comes with slice 2. |

---

## 5. Modules

Maven, groupId `dev.vexelray.knowledge`, Java 25, packages `dev.vexelray.knowledge.<module>`. Dependencies point
downward only.

| Module | Contents | Depends on |
|---|---|---|
| `knowledge-api` | Value types, the entity ID (`Id`), `Timestamp` (moved from `-time` in S5, so `Outcome` can carry one), column types, table and index definitions, the public interfaces of §6 (`Engine`, `Txn`, `Outcome`), error types | JDK only |
| `knowledge-encoding` | Order-preserving key encoding, row codec, varints, CRC32C framing | `-api` |
| `knowledge-time` | `Hlc`, `PhysicalClock`, `ManualClock`, `TimestampCache` | `-api` |
| `knowledge-storage` | `FileIO`, `FaultyFileIO`, log writer and reader, memtable, segment writer and reader, manifest, merge iterator, flusher and compactor (step-driven), recovery | `-encoding`, `-time` |
| `knowledge-index` | The index SPI (architecture.md §10) and the B-tree secondary index over the version store | `-storage` |
| `knowledge-txn` | Catalog, ID generator, transactions, read path, write buffer, the commit sequencer (validation, ranking, group commit), idempotency table, deadline; `Shard`, which assembles them, and `Step` | `-index` |
| `knowledge-shard` | `ShardEngine` implementing `Engine` over `Shard`, the `Driver` interface and a thread-free `ManualDriver`. What a shard-replica runtime's daemons will host later. | `-txn` |
| `knowledge-testkit` | `LocalDriver` (plain threads stepping the shard), the history recorder and checkers | `-shard` (test-scope users only) |
| `knowledge-acceptance` | The native workload binary and the kill test | `-shard`, `-testkit` |
| `knowledge-architecture` | Guards (§9), test scope only | everything |

`knowledge-api` stays JDK-only so the later runtime and client modules can take it without the storage engine.

---

## 6. The API (indicative)

```java
Engine engine = ShardEngine.open(ShardConfig.at(dir), driver);

engine.ddl(Ddl.createTable("person")                       // every row gets an entity ID
        .column("name", ColumnType.TEXT).notNull()
        .column("email", ColumnType.TEXT)
        .uniqueIndex("person_email", "email"));             // a natural key is a unique index

Id ada;
try (Txn t = engine.begin(TxnOptions.snapshot())) {          // snapshot = now, server-assigned
    ada = t.insert("person", Row.of("Ada", "ada@example.org")); // ID known before commit
    Outcome o = t.commit(CommitOptions.sync().idempotencyKey(key)); // blocks until durable
}

try (Txn t = engine.begin(TxnOptions.snapshot())) {
    Optional<Row> row = t.get("person", ada);
    try (Cursor c = t.scanIndex("person_email", KeyRange.prefix("ada"))) { ... }
    CompletableFuture<Outcome> f = t.commitAsync(CommitOptions.async());
}
```

- `Outcome` is `Committed(commitTs)`, `Conflict(rows, winner)`, `DeadlineExceeded`, `ConstraintViolated(...)` or
  `Duplicate(original)`. A failure is always reported, never silent.
- `TxnOptions` carries isolation, an optional trusted client timestamp and the caller's trust, which the server and
  auth slices will later fill from the session.

---

## 7. Design, by component

### 7.1 Keys and rows (`knowledge-encoding`)

- **Order-preserving keys:** each column encodes to bytes whose unsigned lexicographic order equals the value order.
  A type tag per column, nulls first, integers big-endian with the sign bit flipped, floats with the standard
  sign-and-invert transform, text and bytes with `0x00` escaped as `0x00 0xFF` and terminated by `0x00 0x01`.
- **The prefix property:** for composite keys, the encoding of a key's first n parts is a byte prefix of the whole
  key's encoding, and the range that prefix starts holds exactly the keys extending it and nothing else. This is what
  makes hierarchical keys work (architecture.md §3.3): a parent's key is a prefix of every descendant's, and a
  subtree is one range scan. It is fixed now because changing it later means changing the on-disk format.
- **Entity IDs** encode as their 12 bytes, big-endian, which is already order-preserving. The format version of
  each file says the width, so a later 128-bit format reads these as zero-padded.
- **Version keys:** the tuple `(tableId, encodedKey, commitTs descending)`, where the key is the row's ID (or, for a
  hierarchy, its parent's key followed by its ID). Newest first, so "newest version at or below S" is one seek. It is
  ordered as a tuple, with the whole key compared before the timestamp, and not as the bytes concatenated: by the
  prefix property a parent's key begins its children's, and `key | ~commitTs` as one byte string would interleave a
  parent's versions with its children's. Segments store the key's length. (Found in S4.)
- **Index keys:** `(indexId, encodedIndexColumns | encodedPrimaryKey, commitTs descending)`, versioned exactly like
  rows, with tombstones when an update moves an entry. Index reads at S are exact, with no recheck against the row.
- **Row codec:** format byte, column count, null bitmap, fixed-width columns, then variable-width columns behind an
  offset table. Column count in the row is what makes adding a nullable column free for existing rows.

### 7.2 Time (`knowledge-time`)

- `Timestamp` is wall microseconds plus a logical counter, totally ordered, 12 bytes encoded.
- `Hlc` follows the standard hybrid-logical-clock rules over a `PhysicalClock`, and refuses (stops issuing) if an
  observed timestamp is ahead by more than `max_offset`.
- `TimestampCache`: highest read timestamp per key and per scanned range, bounded, with a low-water mark that
  rises as entries are evicted. A commit writing a key gets a timestamp above the cache's value for it.

### 7.3 Storage (`knowledge-storage`)

- **`FileIO`** abstracts open, append, positional read, `force`, atomic rename, list and delete. The real one uses
  `FileChannel`; `FaultyFileIO` loses unforced bytes and can tear the last write at a simulated crash.
- **Log:** segment files of bounded size. Each record is `length (varint) | CRC32C | type | payload`. A commit
  record holds the transaction id, commit timestamp, idempotency key and write set (table or index id, key bytes,
  row bytes or tombstone). DDL commits are ordinary writes to the system tables. Recovery reads forward and stops at
  the first bad checksum or short record, which is a torn tail and is truncated.
- **Memtable:** a concurrent skip list keyed by version key. One writer (the sequencer), any number of readers.
- **Segments:** immutable sorted files of blocks with a block index and footer (format version, checksum). Bloom
  filters were left for later; format 2 has them (slice 6 plan §6.11).
- **Manifest:** the live segments and the log position they cover, replaced by write-temp, force, atomic rename.
- **Flush:** a full memtable becomes immutable, a new one takes writes, the flusher writes a segment and the
  manifest, and log segments wholly covered are deleted.
- **Merge and GC:** the compactor merges segments (size-tiered to start). For each key it keeps every version above
  the GC horizon and the newest version at or below it, and drops tombstones that hide nothing older.
  **Horizon** = min(oldest open snapshot, now − R). Write transactions cannot hold it back past X.
- **Read path:** a merge iterator over the active memtable, frozen memtables and segments, newest first.

### 7.4 Catalog (`knowledge-txn`)

The schema is rows, with ids allocated from a `$sequence` row. A table's id is the classifier in its rows' entity
IDs and its object id in the store. As built in S5, each table's whole definition (columns and indexes) is one
`$table` row, since it is only ever read and written whole; `$column` and `$index` are not separate tables.
The schema at snapshot S is read like any data, and a versioned cache avoids decoding it per statement. A write to a
table guards that table's `$table` row, so a schema change committed after the writer's snapshot refuses it.
Dropping a table writes a catalog tombstone; removing its data in a later compaction is not built yet.

### 7.5 Transactions and the sequencer (`knowledge-txn`)

- **Begin:** the snapshot is the HLC's now, or a trusted client's timestamp if it falls in `[now − X, now +
  max_offset]`, else the transaction is refused.
- **Reads** at snapshot S wait until the applied watermark reaches S (§4), then go through the timestamp cache and
  are recorded in the read set (keys and ranges).
- **Insert** allocates the new row's entity ID from the shard's generator at write time, so the transaction knows it
  before commit. An abort leaves a gap.
- **Writes** are buffered in the transaction, with read-your-own-writes inside it. Constraint checks that need
  only the transaction's own data (`NOT NULL`, types) run at write time.
- **Commit** hands the write set to the **sequencer**, the shard's single writer. Each step it takes a batch of
  pending commits and:
  1. refuses those past their deadline (`snapshot + X`) or already seen by idempotency key (answering with the
     original outcome);
  2. sorts the rest by rank (architecture.md §6.4: priority, newer snapshot, earlier proposed commit timestamp
     clamped to `max(stamp, now − δ)`, trusted over untrusted, transaction id);
  3. validates in rank order: a write conflicts with any version committed after the transaction's snapshot,
     including those accepted earlier in this batch, and unique-index constraints are checked at the same time;
  4. assigns each accepted commit a timestamp above the HLC, the client's timestamp if trusted, and the timestamp
     cache for every key it writes;
  5. appends all accepted commits to the log and forces once (group commit), then applies them to the memtable
     and indexes, advances the applied watermark, then completes their futures.
- **Sync and async** differ only in whether the caller waits. Both outcomes arrive after the force, so an
  acknowledged commit is always durable. A config switch to skip `force` exists for tests only.
- **`READ COMMITTED`** takes a fresh snapshot per statement; write conflicts are still detected.

### 7.6 Indexes (`knowledge-index`)

The SPI from architecture.md §10 (`apply`, `scan`, `cost`, `watermark`, `rebuild`), with one implementation in this
slice: the B-tree secondary index, stored as versioned entries in the same version store (§7.1). It is local: the
sequencer applies it inside the commit. Registration is explicit code in the shard assembly (`Shard`, S6). It becomes
`All<IndexPlugin>` from starters when the runtime arrives.

As built in S6:

- **`apply` is `changes(id, before, after)`:** the entries a row change adds and tombstones, written by the
  transaction into the same commit as the row, so they share its commit timestamp and no reader sees one without the
  other. `before` is the row at the transaction's snapshot; if it changed since, the row write conflicts, so the
  entries are right for every commit accepted. **`scan`** is `bounds(range)` plus `id(entry)`: the transaction reads
  the entry range at its snapshot, with its own writes, as it reads rows. A remote index (later) would apply committed
  changes from the log instead.
- **Entries:** key = encoded indexed values, then the row's ID; value empty. Rows with equal values never conflict on
  an entry, and come back in ID order.
- **Unique indexes** are checked by the sequencer at validation, after the conflict check, against the latest state,
  the batches in flight and the commits accepted earlier in the batch: of concurrent duplicates exactly one commits;
  the rest get `ConstraintViolated`. A row with `NULL` in any indexed column is exempt, as in SQL. Two rows may swap
  unique values in one transaction.
- **Ids and names:** a table's indexes take the object ids after the table's; the `$table` row records them (its
  format 2). Index names are unique across the database, so `scanIndex` takes a name and a `KeyRange` (`all`,
  `equal` on leading columns, `between` leading-column tuples, `prefix` of a leading text column).
- Not built yet: removing a dropped table's index entries, like its rows.

---

## 8. Tests

### 8.1 Deterministic unit tests

- Key encoding: property tests over random values that encoded order equals value order, for every type and for
  composite keys, and that the prefix property (§7.1) holds, including for text containing `0x00` and for empty
  and null parts.
- Row codec round trips, including rows written before a column was added.
- Entity IDs: byte order equals ID order; a 96-bit ID padded to 128 bits keeps its value and its order among other
  IDs; sequence exhaustion within a millisecond borrows the next one; IDs are unique across crashes and restarts, including IDs handed to
  transactions that aborted; the generator resumes above its last reservation.
- HLC monotonicity and `max_offset` refusal under `ManualClock`.
- Log: round trip, torn tail truncation, a corrupted middle record detected.
- Segments, manifest replacement, the merge iterator, GC keeping exactly the right versions around a horizon.
- The sequencer: each ranking tier decides a batch as specified; committed always wins; deadline refusal;
  idempotent retry returns the original outcome, including after a restart; trusted timestamps inside and outside
  the window; a write below a served read is pushed above it.

- The Lean findings as regression tests: a read while a stamped batch awaits its force sees it or waits
  (`clock_wait_not_enough`); a trusted stamp below the clock never produces a version beneath an earlier one
  (`honour_past_hides_write`); a clamped trusted stamp gains at most δ (`clamped_advantage`); the starving execution
  (`starvation`) is reproduced and documented.

### 8.1a Against the Lean model

[`proofs/KnowledgeProofs/Model.lean`](../../proofs/KnowledgeProofs/Model.lean) is executable. Seeded histories (clock
ticks, reads, batches, forces) are run through the Lean model and through the sequencer, and their logs, outcomes
and read results must match.

Decided in S5: the histories cross as a line-based text format, and the Lean side is
[`proofs/Differential.lean`](../../proofs/Differential.lean), a script that calls the model's own `prepare`, `serve`
and `publish`, run with `lake env lean --run` (interpreted from the built proofs: a compiled `lake exe` would compile
all of Mathlib natively). `knowledge-txn`'s `DifferentialTest` generates the histories, runs both and compares them
line for line; it runs with `-Dknowledge.lean=<path to proofs/>` and is skipped without it. The rank clamp δ is off
in these runs, since the model ranks by the raw stamp (`clamped_advantage` is proved separately); the clamp has its
own test.

### 8.2 Crash suite

Seeded runs of a mixed workload on `FaultyFileIO`, crashing at a random write or force, then recovering and
checking: every commit whose future completed is present; no commit is partly present; the recovered state equals
the state after some prefix of the commit order. Runs in CI with a fixed seed set and locally with random seeds.

### 8.3 Anomaly suite

Concurrent workloads on `LocalDriver`, with every operation recorded in a history and checked afterwards:

- **Lost update:** concurrent increments; the final value equals the number of committed increments.
- **Bank transfers:** the total never changes in any snapshot read.
- **Snapshot consistency:** every read in a transaction sees exactly the versions committed at or below its snapshot.
- **Write skew:** the two-doctors case commits both under `SNAPSHOT`, asserted, as the documented limit of the level.

### 8.4 Native and real crash

`knowledge-acceptance` runs a workload (create tables, write, read back, restart, verify) as a JVM program and as a
native binary. A JVM test starts the native binary, kills it mid-workload with `destroyForcibly`, restarts it, and
checks the same invariants as §8.2.

---

## 9. Architecture guards (`knowledge-architecture`)

Read from compiled classes' constant pools, as `vexelray-gui-architecture` and `vexelray-runtime-architecture` do:

1. Module dependencies point only downward (§5); `knowledge-api` references only the JDK.
2. No main class references `java.lang.reflect`, `Class.forName`, `ServiceLoader` or `java.lang.reflect.Proxy`.
3. No main class outside `knowledge-testkit` constructs `Thread`, `ExecutorService`, `ForkJoinPool` or `Timer`.
4. No main class references `dev.vexelray.runtime`, `dev.vexelray.gui` or `dev.vexelray.framework` (until the
   runtime is adopted, when rule 4 changes to "only daemon and deployable modules").

Each guard is shown red on a planted violation in its own test.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`.

| Step | Deliverable | Done when |
|---|---|---|
| **S0 Skeleton** | Parent POM (Java 25; `linux-build-output` profile as in the siblings; `native` profile with `native-maven-plugin` 0.10.3), every module of §5 (empty where empty), the guards, a trivial native main in `-acceptance` | `mvn verify` and `-Pnative verify` green; each guard shown red |
| **S1 Encoding and types** | `-api` types, definitions and `Id`; `-encoding` keys, rows, varints, framing | §8.1 encoding and codec tests |
| **S2 Time** | `Hlc`, `Timestamp`, `PhysicalClock`, `ManualClock`, `TimestampCache` | §8.1 time tests |
| **S3 Log** | `FileIO`, `FaultyFileIO`, log writer, reader, recovery to a list of commits | Log tests; crash suite on the log alone |
| **S4 Version store** | Memtable, segments, manifest, flusher, merge iterator, compactor with GC | Store tests; crash suite through flush and compaction |
| **S5 Catalog and transactions** | System tables, DDL, the ID generator, `Txn`, read path with the applied watermark, write buffer, sequencer, idempotency, deadline, `ShardEngine` | Sequencer tests including the Lean regressions; differential tests against the Lean model (§8.1a); lost-update and snapshot-consistency checks |
| **S6 Indexes** | Index SPI, B-tree secondary index, unique constraint | Index tests; anomaly suite including index scans |
| **S7 Hardening** | Full crash suite (§8.2), full anomaly suite (§8.3), the acceptance workload and kill test (§8.4) | §1 in full |

S1 and S2 are independent and can run in parallel. S3 needs S1; S4 needs S3; S5 needs S2 and S4; S6 needs S5.

---

## 11. Risks

- **Group commit latency on Windows.** `FileChannel.force` can be slow; the sequencer's batching must be measured
  early (S5) so the commit path is not designed around a number that turns out wrong.
- **Merge iterator cost.** Many frozen memtables and segments make reads slow. Size-tiered merging and a cap on
  frozen memtables are the first defence; bloom filters are the next, and are cheap to add later.
- **Native-image and `ConcurrentSkipListMap`, `FileChannel`, `CRC32C`.** All are plain JDK and expected to work; S0's
  native build should touch each early so a surprise shows up in the first week, not the last.

---

## 12. After this slice

Slice 2 is the typed object model and queries over this core (architecture.md M3) with foreign keys, check constraints and online index builds.
In parallel, as soon as `vexelray-runtime` reaches R3, a small step moves `ShardEngine`'s stepped objects onto
daemons in a `knowledge-shard-runtime` module, which is where the runtime's R6 starts.

---

## 13. Left for later

Found or decided while building the slice, and not done in it:

- **A dropped table's data** (rows and index entries) stays in the store; compaction does not yet know which objects
  are dropped.
- **Idempotency keys past the window** are no longer answered from, but are not deleted: the in-memory map and
  `$idempotency` grow until a cleanup writes their tombstones. *Slice 7, W1, deletes them.*
- **The crash suite does not crash DDL**: the table is created before the crashes begin. Schema changes are commits
  like any other, but are not exercised under crashes.
- **The last log segment's blind spot** (S3): a record damaged *after* it was forced, in the last segment only, reads
  as a torn tail and is dropped with what follows. Sealed segments are checked whole.
- **`FaultyFileIO` keeps unsynced directory changes in order** (S4), so a sync that is redundant under that model,
  such as the one after a flushed segment is written, is not shown necessary by the suite.
- **The differential tests are opt-in** (`-Dknowledge.lean`): the Maven build has no Lean toolchain, and CI checks
  only that the oracle compiles. A CI job with both toolchains would run them on every change.
- **Per-client starvation** remains documented, not fixed (§4, architecture.md §17 Q14).
