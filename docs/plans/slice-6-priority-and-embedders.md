# Slice 6: priority transactions and asynchronous embedding versions

Status: **done 2026-12-22.** Drafted and its decisions ruled as recommended by the author on 2026-12-21 (§4); W0 to W7
built by the next day (§10), with the fix of a slowdown W6 found (§6.11). The bounds P-16 leaves to the author, on
embedding, are not set. This is the second half of M7 in
[architecture.md](../architecture.md) §15, and with it the MVP (M0 to M7) is built. What is built, the decisions it
needs, the order to build it in, and how each step is shown to be done.

It holds two pieces that share little code:

- **Priority transactions** (architecture.md §7.3): work that must be atomic and cannot fit in the deadline X. A
  holder of `COMMIT_PRIORITY` claims what it will write, and nobody else can write it until the transaction ends.
  **This changes the commit protocol, so it is proved in Lean before it is built** (W0).
- **Asynchronous embedding versions** (§5.5): a version of a semantic index filled after the entities are written, by
  an **embedder** outside the engine, while other versions keep serving.

**Drafting found four places where architecture.md cannot be built as written.** Each has a decision in §4:

1. **Waiting for coverage does not help a snapshot already taken (P-13).** §5.5 has a query at *T* wait until the
   version's coverage reaches *T*. But a vector commits *after* the edit it is computed from. A read at *T* never sees
   it, however long it waits. The wait has to come before the snapshot is taken.
2. **The embedder's conditional write needs no sequencer change (P-10).** Slice 5 expected one. `embed` already guards
   the entity's row, so comparing source digests at the server's snapshot is enough, and `guards_hold` already covers
   the race.
3. **The changefeed is the wrong work queue for a backfill (P-9).** A feed reaches back 5 minutes. Filling a new
   version over a large table takes hours, and an embedder that restarts would have to compare every row again.
4. **Claims never wait, so there is no lock order to prove (P-4).** §16.1 has priority transactions claim keys in one
   fixed order. If a claim that meets another is refused at once, no transaction waits for another, and no cycle can
   form.

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards with this slice's rules (§9),
   each shown red on a planted violation.
2. **Proved first.** The Lean model has claims and the deadline's exemption, and every earlier theorem still holds.
   The new theorems of §6.1 and §6.6 are proved. No `sorry`, only the standard axioms. `DifferentialTest` runs
   histories with claims through the Java sequencer and the model, and they agree.
3. **A priority transaction outlives X and commits.** While 16 writers update the same table without pause, a priority
   transaction claims rows of it, stays open for more than 3 × X, and commits. Every write to a claimed row in that
   time is refused, naming the claim. Writes to other rows go on. The history checkers find no anomaly.
4. **Claims are always released:** by commit, by abort, by a lost link, by an admin ending the transaction, by its
   greatest age, and by going over budget. After each, a normal write to a row it had claimed succeeds. After a crash
   there are no claims, and nothing of the transaction.
5. **Nothing changes without claims.** A lone commit and a 10,000 micro-commit stream, with no claims held, take at
   most 1.1 times as long as before the slice, by the medians of alternating rounds (P-16).
6. **A vector never lands on text it was not computed from.** Embedders with random delays race random edits, deletes
   and reverts. In every snapshot of the history, each vector's digest is that of a source state its entity had when
   the vector was committed. A planted embedder that skips the check is caught.
7. **Coverage is sound.** Whenever the engine reports a version covered to *C*, every entity changed at or before *C*
   has its current vector, in any snapshot taken from then on. It is checked against a brute-force reading of the
   rows. Within one run of the engine it never falls.
8. **An upgrade, end to end.** On a populated table under steady writes: `doc@v2` is created asynchronous, backfilled
   by an embedder that is killed and restarted midway, made active, then made the default. Queries on `doc` are
   answered throughout, by `v1` before the switch's timestamp and by `v2` after it. Then `v1` is retired and dropped.
9. **Over the wire, and as a role.** 3, 4, 6 and 8 pass in process, on daemons and through a client. The embedder
   logs in as a role that can write vectors and cannot change the text (P-12).
10. **Native.** `mvn -Pnative verify` passes with empty reachability config. The client binary runs a priority
    transaction and an embedder with a deterministic test model against the server binary.

---

## 2. Scope

**In:**

- **Claims** in the sequencer, the lifetime and budget of a priority transaction, and an admin's view of them.
- **`COMMIT_PRIORITY` honoured.** M6 made it grantable.
- **Asynchronous spaces:** the tracker of what is not yet embedded, its coverage, and the life cycle's rules for them.
- **Embedding work:** handing it out, and taking vectors back as conditional micro-commits.
- **An `Embedder`** in the client library: a step object that an application gives its model and drives.
- **The wire** for all of it, and the proofs.

**Out, and where it goes:**

| Not in slice 6 | Where |
|---|---|
| Running models in the engine | Not planned (P-8, §17 Q15) |
| Escalating a client that keeps losing (§17 Q14) | Later. The claims built here are what it would use (P-7) |
| `SERIALIZABLE` and `READ UNCOMMITTED` (§6.5) | Not placed. M9 names only `SERIALIZABLE` across shards. The roadmap lists both without a slice, so **the MVP closes without them** unless the author places them (P-1) |
| A commit larger than one log record (16 MiB) | Later, if migrations need it (P-6). It changes the log format |
| Dropping a retired version automatically | Slice 4's list. It stays manual here |
| Row security on changefeeds (§17 Q27) | Later. P-9 means embedders do not need it |
| Claims that survive a change of leader or owner | M8 and M9. Until then a failover ends a priority transaction |

---

## 3. Rules that hold for the whole slice

The earlier slices' rules hold unchanged. In addition:

- **Nothing acknowledged is ever revoked.** A claim stops commits that have not been decided. It never undoes one.
- **Nothing waits for a claim.** A write or a claim that meets another's claim is refused at once.
- **The sequencer alone grants, checks and releases claims,** in its step. An earlier check may refuse sooner, but only
  the sequencer's counts.
- **Claims and coverage are derived or in memory.** Neither adds a file format or a log record. A crash ends every
  priority transaction, and coverage is worked out again from the rows.
- **The engine runs no model and calls out to none.** An embedder connects to it.
- **Foreground writes never wait for embedding.** Creating an asynchronous version adds no read or write to a
  commit of its entities, and one conflict only: deleting an entity whose vector was written since the snapshot (P-15).

---

## 4. Decisions for this slice

**Ruled as recommended** (the author, 2026-12-21): each row's right-hand column is now the decision. Those that change
architecture.md are carried into it: P-2 to P-7 into §7.3 and §16.1, P-7 into §17 Q14, P-8 into Q15, P-9 to P-15 into
§5.5, P-12 into §12.2, P-13 into Q16, and P-1 into §15. The bounds P-16 leaves to W6 are still the author's.

| | Question | Decision |
|---|---|---|
| **P-1** | What slice 6 holds, and whether it closes the MVP. | **Both pieces in one slice,** priority transactions first since they need proofs. Either could ship alone. The MVP then closes without `SERIALIZABLE` and `READ UNCOMMITTED`, which are written down as unplaced. *Alternative:* two slices. |
| **P-2** | What a priority transaction claims, and when. | **It declares claims as it begins, and its later writes claim as they are made.** `begin` takes rows, whole tables, or subtrees. The sequencer grants them all or none, and the snapshot is taken *after* the grant, so no earlier commit can conflict with them. A write outside them claims its row at that call, and is refused there if the row changed after the snapshot or is claimed. *Rejected:* refusing undeclared writes, since a cascade reaches rows its caller cannot list. |
| **P-3** | What else must be claimed for the commit to be safe from others. Its *guards* can fail it too: the rows its references name, the range of references to a row it deletes, its tables' definitions, and its unique values. | **Two kinds of claim.** A **write** claim is on what it writes; a **hold** is on what it only relies on. Both refuse other transactions' writes. Two holds may overlap, and a write claim overlaps nothing. The engine takes the holds itself, as the writes that need them are made. So a schema change to a table is refused while a priority transaction writes to it. |
| **P-4** | Two priority transactions want the same thing. §7.3 falls back to §6.4's ranking; §16.1 plans a fixed claiming order. | **The first to claim has it; the other is refused at once,** naming the holder. Claims arriving in one batch are taken in rank order. With no waiting there is no deadlock, so §16.1's lock-order proof is not needed. *Rejected:* letting a higher rank take claims away, which throws away hours of the holder's work. |
| **P-5** | What a normal transaction sees when it writes a claimed row. | **A new outcome, `Claimed`,** with the rows and when the claim was made. In an open transaction the write call throws it; for a commit or micro-commit it is the outcome. It is not `Conflict`, because retrying at once cannot help. The holder's role is shown only to `ADMIN`. Reads are never refused. |
| **P-6** | How much, and for how long. | **A budget:** at most 100,000 rows claimed (`knowledge.priority.rows`), where a table or subtree counts the rows in it; one log record's 16 MiB of writes, as for any commit; 4 priority transactions at once (`knowledge.priority.max`); and an age of 1 hour (`knowledge.priority.age`). Going over any of them aborts the transaction with a reason. Old versions are kept from its snapshot on, so the age also bounds that cost. |
| **P-7** | Who may use it, and escalation for starved clients (Q14). | **Only holders of `COMMIT_PRIORITY`,** and only by asking (`TxnOptions.withPriority()`). Holding it does not raise the rank of a role's normal commits. **Q14 stays open:** letting any client take claims after a few conflicts lets any client block rows. It should be decided with numbers from real contention. `SNAPSHOT` isolation only; no trusted snapshot; not on micro-commit streams. |
| **P-8** | Where models run (Q15). | **Outside the engine, as provisional.** The client library gets `Embedder`, an object with a step method that the application gives its model and drives. It owns no thread. |
| **P-9** | How an embedder learns what to embed. §5.5 has it tail the changefeed. | **It asks the engine for work.** The engine must know what is not yet embedded to compute coverage, so it hands that out: `take(space, n)` answers entities with their source fields and a token. Backfill, catching up and restarting are then one path, with no dependence on the feed's 5 minute window. Work taken is leased for 60 s (`knowledge.embed.lease`), so two embedders share it; a lost lease costs a repeat, never a wrong vector. *Rejected:* the feed plus a snapshot, for finding 3. |
| **P-10** | How a stale vector is refused. §5.5 makes the write conditional on the entity's version. | **Conditional on the source digest,** which slice 4 already chose for staleness. The token is the digest of the sources as they were handed out. The server compares it with the entity's sources at its own snapshot, writes the vector, and guards the entity's row as `embed` does today. An edit before the snapshot is found by the digest, and one after it by the guard. An edit to another field does not waste the work, and a text changed and changed back accepts its vector. **No protocol change.** |
| **P-11** | Where the list of entities not yet embedded is kept. | **In memory, by a step,** worked out from the rows and vectors on open and kept current from applied commits, as the vector indexes are. Bounded (`knowledge.embed.pending`, 100,000 entities): past that it goes back to scanning in key order, so a backfill of any size fits. The cost is a scan of each asynchronous version's tables after a restart. *Rejected:* stored rows, written with each entity. They would make a foreground edit conflict with the embedder's commit. |
| **P-12** | What an embedder's role needs. `embed` needs `UPDATE` on the entity's table today, which would let it rewrite the text. | **A new table action, `EMBED`,** which allows `embed`, `unembed` and taking work. `UPDATE` on the table still allows them too. Taking work also needs `SELECT` on the source columns, and under row security gives only rows the role sees. Coverage counts every row, so a role that cannot see them all leaves the version uncovered. |
| **P-13** | What a query on a partly covered version does (Q16). Provisional was: wait, with a hint to accept partial results. | **Answer at once, and say how covered it is; wait only when asked.** `TxnOptions.covering("doc@v2")` waits at `begin` until everything committed before the call has its vector, and only then takes the snapshot (finding 1). It fails after the engine's wait limit, naming the coverage. Without it, a search reads what is there. A stale vector still counts, so an edited document does not vanish from search until it is embedded again. The audit record gives the coverage and how many of the results were stale. *Why not wait by default:* every search would take as long as the model, and all would fail when the embedder is down. |
| **P-14** | When an asynchronous version may become `active` or `default`. Slice 4's check wants every entity current at one instant, which steady writes never allow. | **Once its coverage has reached the timestamp the version was created at,** which means the backfill is done. The change takes no range guards, so it does not conflict with writers. A version stays synchronous or asynchronous for good, as now. |
| **P-15** | Backfill's load on the engine. §5.5 calls the embedder's commits low priority. | **Bounded in number, not ranked lower.** At most 256 vectors per space are out for work or being written (`knowledge.embed.inflight`). A lower rank matters only inside one batch, and an embedder's commit writes only the vector's row, so it can cost a foreground commit nothing but the deletion of that entity or an `embed` of its own. |
| **P-16** | Latency bounds. | **Ratios, as A-21 was ruled:** item 5's 1.1. Embedding throughput with a model that costs nothing, and the time from an edit to its coverage, are measured in W6 and then bounded by the author. |

---

## 5. What the outside does not have yet

Nothing found. The slice needs nothing new from `vexelray-runtime`, elektro-Q or intrabuf. The runtime's missing
per-peer close (M6's G4) does not matter here: a session whose link is lost already abandons its transactions, which
releases their claims.

---

## 6. Design, by component

### 6.1 The proofs of claims (`proofs/`)

**The model.** A `Claim` is an owner, an item (a key or a range, as `ReadItem` is) and its kind, write or hold.
`State` gains the list of claims. Two actions are added:

- `claim` grants a transaction's claims, or refuses all of them;
- `release` drops a transaction's claims.

`Commit` gains the owner of the claims it holds, if any. `judge` then goes in this order:

1. The idempotency key, before `judge` as today. So a resend of a commit already decided gets its first outcome,
   whatever is claimed now.
2. The deadline, unless the commit is a priority transaction's.
3. **New:** `claimed`, if a key it writes is covered by another owner's claim.
4. Conflicts, as today. A commit accepted releases its owner's claims.

**What is proved:**

| Theorem | It says |
|---|---|
| Every theorem of `Safety`, `Batch`, `Feed`, `References` | Still holds. A claim only refuses commits, which adds nothing to the log |
| `claims_exclusive` | No two owners' claims overlap where either is a write claim |
| `claimed_untouched` | From grant to release, nobody else's commit writes a claimed key |
| `claimed_commit_wins` | A commit whose writes and guards are all claimed, each unchanged since its snapshot when granted, never ends in conflict, however long it took |
| `claim_then_snapshot` | A snapshot at or above every timestamp in the log and in flight at the grant meets that condition for claims made as it begins |
| `resent_priority_harmless` | The deadline is what stops a commit resent after the idempotency window from applying twice, and a priority transaction has none. If it wrote anything, its own first commit conflicts with it |
| `deadline_still_bounds` | Every commit without priority is still refused at its deadline |

**As built in W0** (2026-12-21). All of the above is proved, in `Claims.lean`. Changing `judge` cost each older proof
one more case, so claims did not have to move to a layer of their own (§11). `committed_wins` now lists a third way to
lose, `claimed`. Three points for W1 and W2:

- **The exemption from the deadline is tied to the claims.** The plan did not say how a commit is known to be a
  priority transaction's. In the model it is exempt while its owner holds a claim. So one ended by an admin or by age
  cannot commit late, and one resent after the idempotency window is refused at its deadline. That matters because
  `resent_priority_harmless` relies on finding the first commit's versions, and the compactor may have removed a
  deleted row's by then. `Sequencer` should ask `Claims`, not the request's flag.
- **A refused commit keeps its claims** until `release`, which the engine must call as it closes the transaction.
- **Granting is an action between batches** in the model. A step that takes commits and claims together in rank order
  is a sequence of the two.

**A counterexample to keep:** without holds, a priority transaction's commit is refused because a row it references was
deleted (`unheld_guard_loses`).

### 6.2 Claims in the engine (`knowledge-txn`)

- **`Claims`** holds them in the sequencer, under its lock: a map by key, and a sorted list of ranges per object.
  With none held, a commit pays one comparison.
- **Grant.** A claim request is queued like a commit and answered from the step. It checks other owners' claims and,
  for a transaction that already has its snapshot, versions newer than that snapshot: committed, in flight, or
  accepted in this batch. Commits and claims of one batch are taken in rank order.
- **Begin.** The claims are granted, the sequencer publishes what was in flight, and the snapshot is taken at the
  applied watermark after that. The budget is then counted at that snapshot, on the caller's thread, not the
  sequencer's. A transaction over it is aborted before it is handed out.
- **Holds** are taken where `Transaction` adds guards today: a reference's target, the range of references to a
  deleted row, and the `$table` row. A unique index's value is held as the range of its entries, and is checked to be
  free as the claim is granted.
- **Writes by others.** `Transaction`'s write calls look at the claims and throw early. The sequencer checks every
  commit again.
- **The engine's own writes** (`$idempotency`, reserved IDs, `$audit`, backfills of indexes) are not checked. An index
  build stamps entries at its snapshot, below any claim. An online build's catalog change is a commit, and meets the
  hold on `$table`.
- **Old versions.** The horizon is already the oldest open snapshot, so a priority transaction keeps what it can read.
  A deleted row's marker must also outlive it, or a conflict could be missed. That holds by the same rule, and a test
  checks it at an age past R.
- **`Priorities`,** a step method, ends those past their age. The daemon that runs the compactor's step runs it.

**As built in W1** (2026-12-21). The sequencer has claims; nothing in the engine asks for them until W2.

- **`Claims`** keeps each owner's claims as disjoint spans of keys, per object and kind, rather than one map by key and
  one list of ranges. Every question is then one lookup per owner, and there are at most `knowledge.priority.max`.
- **A commit names its owner** (`CommitRequest.owner`), and is exempt from the deadline while that owner holds a claim,
  as W0 modelled it.
- **`Sequencer.claim` and `release`** are queued like commits and answered from the step, after it has published. A
  claim made as a transaction begins ranks as the newest snapshot, so before any commit without priority in its batch.
  A release goes before its batch, unless the batch holds earlier work of the same transaction, and then after it.
  So a commit sent just before its transaction was closed keeps its exemption, and a claim sent just before leaves
  nothing behind.
- **A `Claimed` outcome is remembered** by its idempotency key, as a `Conflict` is, so `$idempotency` rows have a new tag
  (5). It has its form on the wire already, since `OutcomeSpec` had room for it.
- **§1 item 5:** a lone commit took 0.99 of before. The stream's figures first given here (1.03 and 0.91) came from a
  harness that favoured whichever version it loaded first, so they said nothing. W2 measured it again, W1 included.
- **Left for W2:**
  - An index build whose last commit meets a hold on `$table` is refused and tries again at once. It must wait for the
    hold instead, or it spins until that transaction ends.
  - Checking that a unique value is free as its hold is granted.
  - The earlier refusal in `Transaction`'s write calls.

**As built in W2** (2026-12-21). Priority transactions work in process. Over a link they are still refused, until W3.

- **`Priorities`** begins and ends them. Taking a claim, starting to commit and ending exclude each other per
  transaction. So no claim is queued after its release, and one ended by an admin or by age never commits.
- **What a claim covers is worked out twice:** before the grant and again at the snapshot. If the catalog or a row's
  place in its hierarchy changed between, the claims are dropped and it starts again.
- **A claim covers what it names.** `rows` and `table` do not include extensions or vectors, so claiming a table does not
  stop its embedders. `subtree` includes both, since moving or deleting it rewrites them.
- **Claiming a table needs a grant to write it** (insert, update or delete). Otherwise a role could block a table that
  it cannot change. The plan did not say.
- **Every key a write touches is claimed,** index entries too, and one write call is one trip to the sequencer unless its
  claims cover it already. So a migration of a whole table should claim the table.
- **A write call that throws leaves the transaction as it was,** for every transaction. It had to for claims: a
  refused write may not stay buffered.
- **The unique check at the grant was not needed.** Nobody can take a held value, and the grant refuses if anything in
  its range changed since the snapshot. So whether it is free is what the transaction itself sees.
- **A micro-commit ends `Claimed`,** never by an exception, and only after its idempotency key is looked up.
- **An index build waits** while its table's definition is held, and other builds go on.
- **Found: an index build could make a priority transaction conflict.** §6.2 said a build stamps its entries below any
  claim. That was wrong: a build that started after the transaction's snapshot stamped them above it. Builds are now
  stamped at the schema change that made the index. A build that starts so late that those versions may be gone waits
  until no priority transaction is open.
- **Found: a commit over 16 MiB failed the whole shard,** from any client, since the log refused it inside the
  sequencer's step. The byte limit now applies to every transaction, and refuses the write call that goes over.
- **Shown by** `ClaimTest` and `PriorityHistoryTest`. Taking out each kind of hold makes its own test fail. The history run
  has 16 writers and three priority transactions, each open longer than 3 × X, and no anomaly.
- **§1 item 5, measured again:** each version alone in its JVM, 10 runs of each, alternating. A lone commit is 1.00 of
  before the slice (1.98 ms), and 10,000 micro-commits 0.96 (704 ms against 732 ms).

### 6.3 The API and administration (`knowledge-api`)

```java
TxnOptions options = TxnOptions.snapshot()
        .withPriority(Claim.rows("doc", ids), Claim.table("tag"), Claim.subtree("folder", root));
try (Txn t = engine.begin(options)) {
    ...
    Outcome o = t.commit(CommitOptions.none());
}
```

- `Security.priorities()` answers the open priority transactions to `ADMIN`: role, when begun, snapshot, rows claimed,
  bytes written. `Security.endPriority(id)` aborts one.
- Each priority transaction's beginning and end is recorded in `$audit`, with how it ended. A-14 records only a
  session's first use of a privilege. These are rare and block others, so all of them are recorded.

### 6.4 The tracker and coverage (`knowledge-txn`)

- **Pending.** An entity is pending in an asynchronous version if it has no vector there, or a stale one. It is
  pending **since** the commit that made it so.
- **`Coverage`,** a step object per version, follows applied commits as the vector step does. For each it compares the
  entity's source digest with its vector's. The sequencer only appends to its list.
- **Covered to *C*:** the largest timestamp, at most the tracker's position, below every pending entity's since. With
  none pending, it is the position.
- **Scanning.** On open, on a version's creation, and when more are pending than the bound, the tracker scans the
  tables in key order at the applied watermark. Entities past the scan's place are left for it to reach. One the scan
  finds pending counts as pending since the beginning, because its row does not say when its sources last changed.
  Coverage stays where it was until those are done, so it never falls; after a restart it starts from nothing.
- **Work.** `take` gives entities from the pending list that are not leased, oldest since first, and lets the scan
  move on as they are done. The lease is in memory.

### 6.5 Vectors back in, and queries (`knowledge-txn`, `knowledge-query`, `knowledge-exec`)

- **`Write.embed(table, id, space, vec, instruction, token)`** joins a micro-commit's writes. The outcome of one whose
  token no longer matches is a new `Outcome.Stale`. An edit that slips in after the check ends it as `Conflict`, by the
  guard. Either way the entity is still pending and is handed out again with its new text. An
  entity deleted meanwhile is `Stale` too.
- **The digest** stored with the vector includes the instruction, as now. The token is the digest of the sources
  alone, 8 opaque bytes to the client.
- **The version's life cycle** follows P-14. Nothing is enforced on the writes of its entities in any state. Work is
  handed out while it is `building`, `active` or `default`, and refused once it is `retired`.
- **`covering`** is checked where `Shard.begin` picks its snapshot. It takes *T* as the clock at the call, waits for a
  coverage of at least *T*, then takes the snapshot. The wait is told by the tracker's step, and never holds the
  `Sessions` thread.
- **Searches** need no new path. Vectors arrive by ordinary commits, and HNSW follows them as it does today. The audit
  line gains `covered to <C>, <n> of <k> stale`, from comparing the digests of the results only.

### 6.6 The proofs of coverage (`proofs/`)

`Coverage.lean`, on the commit model, with bodies as `References.lean` has them:

| Theorem | It says |
|---|---|
| `vector_matches` | A vector committed with a matching digest and a guard on its entity is, at its commit timestamp, computed from the entity's sources at that timestamp. From `guards_hold` |
| `coverage_sound` | If the tracker at position *A* reports *C*, then in every snapshot at or above *A*, an entity without its current vector was changed after *C* |
| `coverage_rises` | Between scans, coverage does not fall as the log grows |
| `late_vector_unseen` | The counterexample of finding 1: a read at *T* misses the vector of an edit at or before *T*, whatever the coverage has since become |

**As built in W0** (2026-12-21). All four are proved. `coverage_rises` holds for every step of the tracker, scans
included, because its report never goes below what it was before a scan began. `covered_current` was added: the same
promise from the reader's side. Two points:

- **§1 item 7 is worded too strongly.** An entity changed before *C* and again after it has no current vector, and
  coverage does not promise one. What is proved, and what `CoverageTest` should check, is that an entity without its
  current vector had its sources written, or its vector removed, after *C*.
- **A digest collision is outside the proof.** The model takes the 64-bit digest to be the sources themselves.

**As built in W4** (2026-12-22), in process. What the text above leaves open or puts otherwise:

- **`Coverage` is the tracker of one version, and `Coverages` hosts them** in a sixth step, `coverage`, with its own
  daemon. It is apart from the vector step because that one may spend minutes building an index. Commits wake it, and
  nothing in it is due by time.
- **A batch is read at one timestamp.** The step follows up to 1,000 changes at a time, each entity looked at as of
  the same applied watermark. The report moves only once all of them are followed. Moving it with part of a batch would
  promise what a snapshot between the two does not hold.
- **An entity is pending since the first change after its last vector,** though the step sees both in one batch. The
  first build looked only at the end of the batch, so an entity edited without pause stayed pending from the start. It
  held coverage at nothing and the head of the work list, and the version could never become active. The full build found
  it, on daemons. The model never had it: it follows one commit at a time.
- **An idle version is covered to now.** With nothing left to follow, the position is the applied watermark when asked,
  so an idle shard needs no step for it.
- **The scan waits at half the bound** (`knowledge.embed.pending`), which leaves room for what writers make pending
  behind it. Going over the bound starts it again, as planned.
- **`Engine.take(space, n)` and `Engine.coverage(space)`** are the calls. Both refuse a version that is synchronous or
  retired. Until W5 adds `EMBED`, taking work needs `UPDATE` on the version's tables and `SELECT` on its sources. Over a
  link both calls, and a vector write, are refused until W5.
- **A lease ends early** when any vector of its entity is followed, and when the vector it asked for is refused. The
  first was found by `CoverageTest`: an entity edited just after its vector landed waited out the 60 s for nothing.
- **`Stale` is decided as the commit is made, not at the write call.** A vector sent again under an idempotency key
  already decided gets the first outcome, though its sources have changed since.
- **Setting an asynchronous version active** waits for the tracker to reach the call, and for a scan that has found
  nothing amiss, up to the engine's wait limit (30 s). A refusal names an entity that lacks its vector. Creating a
  version already `active` still checks every row, as before.
- **Shown by** `CoverageTest` (random histories of 300 steps, with restarts, bounds of 1, 5, 12 and 100,000, and two
  versions, one over two tables and one stored under another), `EmbedRaceTest` and `EmbedWorkTest`, the last two on
  daemons as well. `CoverageTest` runs 16 histories, and passed 80.
- **Planted faults:** §8's two are each caught: the digest check removed (which `EmbedRaceTest` also keeps as a test
  of its own) and the guard removed. So are ten more in the tracker, its leases and the resend. **One is not:** a
  tracker that starts without waiting for a batch already fed but not yet published. No test can hold that moment open,
  so the wait rests on reading the code.

**As built in W5** (2026-12-22): `covering`, the audit line and `EMBED`. What the plan leaves open or puts otherwise:

- **A wait is an object, `CoverageWait`,** ended by the coverage step. In process the caller waits on it, at most the
  engine's wait limit (30 s). `Sessions` keeps it with the request, and a local message says when to go on, so a wait
  holds neither its thread nor one of the job pool, where the waiters could have kept out the embedders they wait for.
- **Making an asynchronous version active waits the same way** over a link. In W4 it could hold the `Sessions` thread
  for 30 s.
- **`covering` takes a version, or a base for its default** (`doc@v2` or `doc`). A synchronous version that is active or
  the default has nothing to wait for. One still building is refused, since nothing says what it lacks, and so is a
  retired one, a role that does not see it, and a snapshot chosen beforehand. It goes with `READ COMMITTED`, and with
  a priority transaction, which claims only after the wait.
- **The audit line is of the statement's snapshot.** A report made at one position promises only of snapshots at or
  above it, so a search in an older snapshot is answered from the last report kept from before it, and says `not covered yet` if none reaches back that far. The line gains `covered to <C>, <n> of <k> stale`
  for an asynchronous version only. `EmbedRaceTest` checks every such line against the history.
- **`EMBED` is a table grant with no row policies.** Under row security it reaches the rows the role reads, and `UPDATE`
  the rows its policy lets it update. It gives no right to claim rows. A refusal says `may not embed <table>`.
- **Planted faults:** twelve in the wait, the audit line, `EMBED`, the server's sessions and the `Embedder`. Ten were
  caught at once. Two were not, and their tests were made stronger until they were: a role that embeds a row it does
  not see, and a wait that only commits to other tables could end.
- **Found by the full build:** reports less than 10 ms apart were not kept at first, so a search right after its wait
  could say `not covered yet`. Every report that raises the coverage is kept now, and the older half is thinned once
  there are 4,096.
- **The coverage daemon's frame is 1 ms,** as the feeds' is. At the default 33 ms, which W4 left, a wait for a coverage
  took 34 ms on daemons, and so did new work before it was handed out. Both take under 2 ms now.

### 6.7 The embedder (`knowledge-client`)

```java
Embedder e = Embedder.of(engine, DocV2_.TYPE, texts -> model.embed(texts));
while (running) {
    if (!e.step()) { pause(); }       // took work, ran the model, or sent vectors
}
```

- `step` takes a batch, calls the model on the caller's thread, and sends the vectors on a `CommitStream`. `Stale`
  and `Conflict` need nothing: the work comes round again.
- An error from the model leaves the work to its lease, so it is tried again. The entity's id and the count of
  failures are given to the application, since one text the model always refuses holds coverage back for good. The
  application's way out is to embed it itself, or change it.
- It works on any `Engine`, in process or over a link.

**As built in W5** (2026-12-22):

- **`Embedder.of` takes a version whose one source is text;** `ofRows` takes any, and gives the model the source rows. A
  null text is given as the empty one. A batch is 32 unless told otherwise.
- **A model that fails on a batch is run on each of it alone,** so one text it cannot embed keeps no vector from the
  others. A wrong number of vectors, or one of the wrong type or size, is a failure too, and never written.
- **`onFailure` is called only within `step`,** with the entity, its sources, how often it has failed since its last
  vector, and why. A vector the engine refuses for good is told there too, at a later step.
- **It is an `AutoCloseable`,** since it holds a stream. Closing it leaves what is sent to land.

### 6.8 The wire (`knowledge-wire`)

- `Begin` gains the claims and the version to cover. The `priority` flag is there already.
- New requests: `TakeWork`, `Priorities`, `EndPriority`, each with its privilege in `Requests.PRIVILEGE`, and their
  replies.
- `WriteSpec` gains the vector write, and `OutcomeSpec` gains `Claimed` and `Stale`. Golden payloads are written for
  the new records and rewritten for the changed ones. No release has fixed the older forms yet.
- A lost link abandons a priority transaction as it does any other. Its commit, if sent, is settled by its key.

**As built in W3** (2026-12-21), for priority transactions. The embedding half of this section is W5's.

- **Begins and writes run on the job pool** (`PriorityJob`), as queries do, because each may wait for the sequencer to
  grant a claim and `Sessions` serves every client on one thread.
- **What comes for the transaction meanwhile is held, not refused,** and handled in the order sent. A client sends
  inserts without waiting (C-11), so the rule for a query (one request at a time) would have refused most of them.
  The next page of a scan waits too, since a client may insert as it scans. That rule was found by reading: the test
  that inserts as it scans passed without it as well.
- **A write that needs its own claim takes about 1.5 ms,** in process and over a link, and 10,000 of them 15 s. With the
  table claimed first it is 0.05 ms over a link. So a migration should claim what it will write as it begins.
- **Closing one answers once its claims are gone.** What was waiting behind the call under way never runs.
- **A refusal keeps its outcome over a link:** `Refused` gained it, so a client gets the same `WriteRefused`. An insert's
  comes at the transaction's next other call, as every insert's does.
- **`Priorities` and `EndPriority`** share a reply, `PriorityList`. Both need `ADMIN`.
- **After a lost link an application may meet its own old claims** for a moment: until the server sees the link is
  lost, or while a begin that was on its way reaches the next session and is abandoned. It is refused as `Claimed`, and
  a retry succeeds.
- **A new guard:** the client's link must list every record of `Wire`. One left out is dropped as it is sent, and its
  request waits out its deadline, which is how the two new requests first failed.
- **Shown by** `ClaimTest` and `PriorityHistoryTest` on daemons and through a client, the second also as a granted role
  without `ADMIN`, and `PriorityLinkTest`: the link cut while one begins, writes, is idle and commits. Two of
  `ClaimTest`'s 19 hold back the index builder, so they run in process only.
- **`StreamThroughputTest` failed about every other run** at this commit, and on W2's code as well. Found and fixed in
  §6.9.

**As built in W5** (2026-12-22), for embedding:

- **`TakeWork` and `AskCoverage`** are the requests, answered with `WorkList` and `CoverageFound`. `Begin` gained
  `covering`, and `WriteSpec` a nullable `VectorSpec`. With neither a row nor a vector it is a deletion.
- **Taking work runs on the job pool** (`TakeJob`), since under row security it may read many entities before one that
  the role reaches.
- **A `WorkList` stops once its sources pass a page** (16 MiB), as a page of rows does. The limit is kept while work is
  leased, so nothing is leased and then left out of the answer.
- **A wait is ended a little before the client's own deadline** if that comes first, so the client hears how far the
  version is covered and not only that no answer came. It ends with its link, too.
- **Shown by** `EmbedWorkTest`, `EmbedRaceTest`, `CoveringTest`, `EmbedderTest` and `UpgradeTest`, each in process, on
  daemons (`EmbedRaceTest` since W4) and through a client; two of them as a granted role under row security as well; and
  `CoverageLinkTest`: a link cut while a begin waits, a client with a short deadline, and 96 MiB of text to embed.

### 6.9 What a read waits for (`proofs/`, `knowledge-txn`)

**Built 2026-12-22,** between W3 and W4, asked for by the author once the stream's slowness was traced to it.

- **The cause.** For each micro-commit the server looks up its table, and since M6 its role, as of now. A read as of
  now waited for every commit in flight, so each lookup during a log force waited for that force (about 0.9 ms), and the
  commits meant to share the next one waited behind it. A force carried about 6 commits of a possible 1,000. This was so
  since slice 5: the code C-16 was measured on fails its own bounds in some runs too.
- **The rule now.** A read waits only for the commits in flight that write a key it covers.
- **Proved first.** `canServe` in the model. `snapshot_consistent`, `reads_repeatable` and `read_stable` hold as they
  were stated, and `read_your_writes` now for the narrower wait. `canRead` stays as the applied watermark, which feeds
  and coverage promise. `served_is_for_its_item` is the trap it opens: a read served says nothing of another item.
- **Where the engine leaned on the old rule.** Every read of the store was checked. Three read what they had not been
  served, and relied on an earlier read of the catalog having waited for everything:
  - A vector search through a graph. It now asks for the vector table's range. Without that it answered during a force
    without the new vector (`HnswTest.aSearchWaitsForAForceThatBringsVectorsAndOtherReadsDoNot` fails without it).
  - What a claim covers (`Priorities`), and the next catalog id (`Shard.nextId`). Each waits for the applied watermark,
    as before.
- **Shown by.** `DifferentialTest`: 2,000 histories agree with the model, and with the old rule put back in the Java they
  do not (the fourth differs). `SequencerTest.aReadWaitsOnlyForTheCommitsThatWriteWhatItCovers`.
- **Measured.** `StreamThroughputTest`, every round of four runs, one of them in the full build: 35,439 to 49,284
  commits/s in the VM and 15,213 to 18,077 over TCP. Two runs just before the change: 4,151 to 6,287, and 5,058 to
  6,827. A stream in process gave 8,831 to 13,279 before, and 64,022 to 75,560 since. Sixteen threads in process are not faster.
- **C-16's bounds are unchanged,** and now far below what is measured. New ones are the author's.
- **Left:** a session of a role looks its role up several times for each micro-commit, where once would do. That is
  probably why a stream over TCP, whose session has a role, gains less than one in the VM, whose session is the owner.
  Its cost once data is flushed is in §6.10.

### 6.10 Native, and the embedding numbers

**As built in W6** (2026-12-22):

- **Native (§1 items 8 to 10).** The client binary (28.1 MB) has two parts more, run against the server binary (26.8 MB)
  over UDS and TCP, and with the engine embedded. Both binaries are built with no reachability config. The same runs on
  the JVM are in `ClientWorkloadTest`.
  - `claims`: a priority transaction claims five rows and stays open for 1.8 s against a server whose deadline is
    500 ms, then commits. Every write to a claimed row in that time is refused, naming the claim, the others go on, and
    a normal transaction as old ends `DeadlineExceeded`. Another client is killed while it holds a claim on the
    table, and the server releases it.
  - `embed`: an embedder with a deterministic model logs in by token as a role with `EMBED` and `SELECT` alone. It is
    killed midway and run again to the end, and is refused a change to the text. The admin then makes the version the
    default and drops the old one, and a restarted server finds it so, reads its coverage up again and embeds an edit.
- **The numbers (P-16),** by `EmbedThroughputTest`: vectors of 768 dimensions from a model that costs nothing, one
  `Embedder`, batches of 32, default settings on a real directory (Windows). Two runs of three rounds, slowest to fastest
  round. The stream beside it is of rows with as many bytes, and waits for nothing.

  | | In process | Client, in-VM | Client, loopback TCP |
  |---|---|---|---|
  | **In the memtable:** vectors/s | 26,067 to 32,581 | 23,699 to 25,012 | 12,375 to 17,087 |
  | the stream, commits/s | 38,628 to 41,635 | 27,705 to 31,750 | 15,671 to 17,073 |
  | an edit covered, median (p99) | 4.1 ms (7.3) | 4.1 ms (7.1) | 3.9 ms (32.2) |
  | **With 192 MiB more written:** vectors/s | 1,856 to 5,604 | 1,890 to 3,698 | 816 to 1,651 |
  | the stream, commits/s | 2,354 to 7,345 | 1,944 to 4,600 | 581 to 1,303 |
  | an edit covered, median (p99) | 4.1 ms (6.1) | 3.9 ms (14.8) | 4.1 ms (22.7) |

  An edit's time is from its acknowledgement, with an embedder that looks for work every millisecond. The bounds are the
  author's to set; the test sets none.
- **Found: writing slows five to twenty-five times once a store has segments.** It is not the embedder's: a plain stream slows
  as much, and by a profile it is reads of the catalog.
  - `Catalog.at` and `SecurityCatalog.at` keep what they decoded, but find which version is current by scanning the
    catalog's objects, on every call. Each scan reads, checks and decodes one whole block of every segment. The
    sequencer's check that a key was not written since its snapshot does the same. No block is cached, and nothing says
    that a segment does not hold a key.
  - A micro-commit makes several such calls, and a session with a role makes many more (§6.9), so TCP suffers most.
  - No test saw it, because `StreamThroughputTest` and the others stay inside one 64 MiB memtable.
  - **Fixed since:** §6.11.

### 6.11 Reads once a store has segments

**As built** (2026-12-22), before W7, by the author's choice. Three parts:

- **The catalog is found without reading it.** `VersionStore.follow` notes when some objects change, as commits are
  applied (`Changes`). `Catalog` and `SecurityCatalog` keep each decoded state by the change that made it, so a snapshot
  finds its state by the newest change at or below it. A state not kept is read *at that change*, never at the caller's
  time, so it cannot hold half of a commit being applied. The last 1,024 changes are kept; a snapshot older than those,
  or than the opening, scans as before.
- **Validation skips segments that hold nothing new.** The sequencer asks whether a key or range was written *after the
  snapshot* (`newestTimestampAfter`, `newestTimestampInAfter`). A segment whose newest timestamp is not after it is not
  read, so a commit on a recent snapshot reads no file to be judged.
- **Segment format 2** adds to the index the segment's newest timestamp and, for each block, a Bloom filter over its keys
  (10 bits a key, 7 probes). A point read skips a segment that can hold nothing newer than what it has found, and a
  block whose filter refuses the key. Format 1 still reads, without skipping, until a compaction takes it.
- **The trap:** a newer segment does not always hold the newer version, because an index build writes entries at its
  snapshot, below commits already flushed. So skipping goes by timestamps, never by a segment's place in the list.
- **Shown by.** `FlushedReadsTest`: 100 commits as a role read no block, before and after a restart, and old snapshots
  keep their schema and grants. `VersionStoreTest` and `SegmentFileTest` check the new reads against the model, in both
  formats. Six planted faults were each caught, one of them only after its test was made stricter.
- **Measured** by `EmbedThroughputTest` with 192 MiB written, median of seven rounds, against the commit before on the
  same machine:

  | | In process | Client, in-VM | Client, loopback TCP |
  |---|---|---|---|
  | the stream, commits/s | 3,243 → 37,397 | 2,316 → 29,483 | 619 → 16,914 |
  | vectors/s | 2,742 → 17,369 | 2,001 → 14,442 | 852 → 10,976 |

  The stream runs as fast as it does in the memtable. Single rounds, each under a tenth of a second, still vary: the
  slowest for vectors were 3,325, 6,150 and 9,493. An edit is still covered in a median of about 4 ms.
- **A test made less dependent on the machine.** `UpgradeTest` failed once in a full build: 34 writes fitted into the
  upgrade, and it wants more than 50. Twelve runs of each build, idle and with every core busy, did not show it again
  and gave about as many writes before this change as after (118 to 138, and 94 to 154, when busy). It now waits for
  the writes.
- **Left: no block is cached.** Filling a version reads each document three or four times, and each time reads and
  checks its block, so vectors in process reach about two thirds of their rate in the memtable. A cache would need a
  size, which is the author's to set. A scan of a range (a unique check, for one) still reads a block of every segment.

---

## 7. Modules

No new module.

| Module | Changes |
|---|---|
| `proofs/` | Claims in `Model.lean`, `Claims.lean`, `Coverage.lean`, and `Differential.lean`'s new lines |
| `knowledge-api` | `Claim`, `TxnOptions`, `Outcome.Claimed` and `Stale`, `Write.embed`, `Action.EMBED`, work and coverage, `Security`'s two calls |
| `knowledge-txn` | `Claims` in the sequencer, `Priorities`, `Coverage`, holds in `Transaction`, P-14's life cycle |
| `knowledge-query`, `knowledge-exec` | Coverage and staleness in the audit record |
| `knowledge-shard`, `knowledge-shard-runtime` | The two steps hosted; `Sessions`' new requests |
| `knowledge-wire`, `knowledge-client`, `knowledge-embedded` | §6.8; `Embedder` |
| `knowledge-processor` | `synchronous = false` checked and documented; it is generated already |
| `knowledge-testkit`, `knowledge-workload` | The checkers of §8, the upgrade scenario, the native runs |

---

## 8. Tests

- **`DifferentialTest`** with claims, releases and priority commits in its random histories.
- **`ClaimTest`,** on a manual clock:
  - each way a claim ends (§1 item 4), and each limit of P-6;
  - each kind of hold, shown needed by removing it: a referenced row deleted, a reference added to a deleted row, a
    unique value taken, a schema change;
  - overlaps by row, table and subtree, of write claims and holds.
- **`PriorityHistoryTest`:** §1 item 3's run, under the history checkers.
- **`EmbedRaceTest`:** §1 item 6, with 3 embedders. Planted: the digest check removed, and the guard removed. Each
  must be caught.
- **`CoverageTest`:** after random steps, the reported coverage against a reading of every row (§1 item 7), across
  restarts, going over the bound, and a scan in progress.
- **`UpgradeTest`:** §1 item 8.
- **Grants:** M6's grant matrix gains `EMBED`, taking work, and the priority requests.
- **Latency:** `CommitLatencyTest` and the stream's throughput, before and after (§1 item 5).

Long runs take a size by a system property and default to about a minute.

---

## 9. Architecture guards (`knowledge-architecture`)

1. Only `Sequencer` changes `Claims`.
2. Every `Wire.UP` record is in `Requests.PRIVILEGE` (M6's guard 4, which covers the new ones as it stands).
3. `Embedder` constructs no thread, executor or timer: the existing rule, with `knowledge-client` shown covered.

Each new one is shown red on a planted violation.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`.

| Step | What | Shown by |
|---|---|---|
| **W0** | The rulings on §4 (done). Claims in the model, `Claims.lean`, `Coverage.lean` | `lake build`, no `sorry`, standard axioms only |
| **W1** | `Claims` in the sequencer; the deadline's exemption; `Outcome.Claimed` | `DifferentialTest` with claims; §1 item 5 |
| **W2** | Priority transactions: begin, holds, budget, age; administration; the audit | `ClaimTest`, `PriorityHistoryTest` in process |
| **W3** | Priority over the wire and as a role | §1 items 3 and 4 on daemons and through a client |
| **W4** | The tracker, coverage and work; `Write.embed`; P-14's life cycle | `EmbedRaceTest`, `CoverageTest` in process |
| **W5** | `covering`; the audit record; `EMBED`; the wire; `Embedder` | The same through a client; `UpgradeTest`; the grant matrix |
| **W6** | Native; the embedding numbers (P-16) | §1 items 8 to 10 |
| **W7** | architecture.md says what was built (§5.5, §6.3, §6.4, §7.3, §12.2, §15, §16.1, §17 Q14 to Q16); the MVP is closed in the roadmap | The docs say what was built |

W4 needs only W0, so the two halves can be reordered if embedding is wanted first.

**As built in W7** (2026-12-22): the docs say what was built. Slice 6 is done, and with it the MVP.

- **architecture.md** §5.5 and §7.3 now describe the design as it was ruled and built, where they had the older one with
  corrections beneath. §6.3 to §6.5, §7.4, §12.2, §15, §16.1 and §17 Q14 to Q16 say what is there.
- **§1, item by item:** 1 and 10 by `mvn -Pnative verify` on the commit before this step (1,100 run, 0 failed, 26
  skipped), and §9's guards; 2 by `lake build`, `AxiomCheck` and `DifferentialTest`, run again for this step; 3 by
  `PriorityHistoryTest`; 4 by `ClaimTest` and `PriorityLinkTest`; 5 by §6.2's figures; 6 by `EmbedRaceTest`; 7, as
  §6.6 reworded it, by `CoverageTest`; 8 by `UpgradeTest`; 9 by those suites on daemons, through a client and as a role,
  save that `ClaimTest` runs two of its tests in process only (§6.8).
- **Found: four parts of §6 and §7 were never built,** and architecture.md did not say so: the client's own clock and
  its local abort at the deadline; the engine's retry of a single statement; the cap on old versions with "snapshot too
  old", which only the roadmap listed; and an end to a transaction left open. The last makes a sentence of §6.3 untrue
  as built, since a forgotten transaction does hold back cleanup. Each is now written where it is designed, in §15 and
  in the roadmap, and the last is §17 Q33.
- **Found: `DifferentialTest` is skipped by `mvn verify`,** which has no Lean toolchain to give it, and CI only runs the
  model on one history. So a change to the sequencer must run it by hand ([building.md](../building.md#proofs)). Run
  for this step, on §6.11's sequencer, 2,000 histories agree.
- **features.md, building.md and the README** gained what M6 and this slice built. The server and client commands in
  building.md were from before logins, and would have been refused.

---

## 11. Risks

- **The proofs may cost more than the code.** `judge` is under every theorem of the commit model. The change only adds
  refusals, so most proofs should gain one case, but `Safety.lean` splits on the outcomes in six places, and
  `References` and `Feed` build on it. If it fights back, claims move to a layer before `prepare`, with the
  idempotency check proved to come first.
- **A priority transaction blocks people.** Claiming a table stops every write to it for up to an hour. The budget,
  the age, the admin's view and the audit are the answer. The defaults of P-6 are guesses.
- **16 MiB is small for a migration.** 100,000 rows of more than about 160 bytes do not fit in one commit. The error
  must say so early, as writes are made, not at commit. If real migrations hit it, commits of several log records are
  the next step, and change the log format.
- **Old versions pile up** behind a priority transaction, on every table and not only those it claims.
- **One text the model refuses holds coverage back for good,** and with it `covering` and P-14's activation. The
  embedder reports it (§6.7). A way to mark an entity as not embeddable is left until it is needed.
- **The scan after a restart** reads every entity of each asynchronous version. Until it ends, `covering` waits.
  Saving the tracker with the vector index's checkpoint is the fix if it is too slow.

---

## 12. After this slice

M7 and the MVP are done: one node, embedded and as a server, without what architecture.md §15 lists. **M8**
(replication) is next. It must decide
what a priority transaction does when its leader is lost; the claims are in the leader's memory, so as built here it
ends. Escalation for starved clients (Q14) can use claims once there are numbers to set it by.
