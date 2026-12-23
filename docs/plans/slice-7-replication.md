# Slice 7: replication

Status: **draft, 2026-12-22.** The decisions in §4 are recommendations, for the author to rule on; nothing is built.
This is M8 in [architecture.md](../architecture.md) §15: what is built, the decisions it needs, the order to build it
in, and how each step is shown to be done.

A shard gets copies on other machines. One replica leads and does what the single node does today. The others hold the
same log, acknowledge it, and take over when the leader is lost. Nothing acknowledged is lost while a majority of the
replicas survive, and followers can answer reads.

**Drafting found six places where the design or the code does not carry over as it stands.** Each has a decision in §4:

1. **A new leader does not know what the old one served (N-4).** A commit is stamped above every read already served on
   its rows, from a cache in the leader's memory. After a restart today, the shard waits out `max_offset` on its own
   clock, which is enough on one machine. Another machine's clock may be behind, and the old leader may still be
   running, cut off and serving reads. The new leader's first commits could land beneath those reads.
2. **Recovery replays everything in the log (N-5).** With replicas, the end of a log may hold records that no majority
   has, and that a new leader replaces. They must not be applied, and the log has no way to replace them: it only
   appends, and its sealed segments never change.
3. **Idempotency keys are never deleted (N-9).** Every commit through a client writes one, and opening the sequencer
   reads them all. Slice 1 left the cleanup for later. A new leader would read them all before its first commit, so
   failover would get slower for as long as the database lives.
4. **A replica that loses its disk must not come back as itself (N-7).** It has forgotten its votes and what it
   acknowledged, so a commit held by two of three could be lost with one failure. It has to join as a new replica, so
   changing the set of replicas is part of this slice, not a later one.
5. **Leading closed timestamps need placement units (N-11).** The roadmap puts them in M8. A lead is set per unit, for
   reference data that is rarely written, and units arrive in M9. With one unit per shard, every commit would wait.
6. **The runtime cannot yet address several connect ends (§5, G1).** What a runtime sends goes up every connect end that
   carries the topic, and the number of ends is fixed when it is compiled. A leader has to send each follower its own
   part of the log.

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards with this slice's rules (§9), each
   shown red on a planted violation.
2. **Proved first.** The theorems of §6.1 are proved, with no `sorry` and only the standard axioms, and every earlier
   one still holds. The Java replication core and the model agree on random schedules of messages, losses, crashes and
   elections.
3. **Nothing acknowledged is lost.** In a simulated cluster of three and of five, under random partitions, delays,
   reordering, crashes, torn writes and clocks up to `max_offset` apart, every acknowledged commit is in every later
   leader's store, once. The history checkers find no anomaly across any number of leaders.
4. **A failover, for real.** Three replica processes on one machine, with writers and streams running. The leader is
   killed, ten times over. Each time writes are accepted again within 5 s, every acknowledged commit is there, and every
   commit whose answer was lost is settled by its key.
5. **A cut-off leader does no harm.** Cut from both followers, it acknowledges nothing, stops answering reads when its
   lease ends, and steps down. No read it served is contradicted later.
6. **Followers read exactly.** A read-only transaction on a follower sees exactly the leader's rows at its snapshot, on
   random histories. A client reads its own writes there.
7. **Replicas join and leave.** One replica grows to three under steady writes, one is replaced after its disk is wiped,
   and the three shrink back to one. Each step holds item 3. A newcomer behind the kept log catches up from a copy of
   the segments.
8. **One replica costs what it did.** With no copies, a lone commit and a 10,000 micro-commit stream take at most 1.1
   times as long as before the slice, by the medians of alternating rounds. Nothing runs while the shard is idle.
9. **A store of today's format opens,** keeps its rows, and can then grow replicas.
10. **Native.** `mvn -Pnative verify` passes with empty reachability config: the native server binary as three
    processes, the native client binary against them, and a kill of the leader.

---

## 2. Scope

**In:**

- **`knowledge-raft`:** elections, log replication, changes of membership, as a library with no thread, clock, file or
  link of its own.
- **The log and manifest formats** that carry terms and indexes, and the reading of today's.
- **Leading and following** in a shard: what runs only on the leader, taking over, and stepping down.
- **The leader's lease,** as a timestamp the log holds.
- **Catching up** a new or distant replica, by copying segments.
- **Followers' reads** at a closed timestamp.
- **The client** finding the leader, and following it when it changes.
- **Links between replicas,** and how replicas know each other.
- **Deleting expired idempotency keys.**
- **The proofs,** and a simulated cluster in the testkit.

**Out, and where it goes:**

| Not in slice 7 | Where |
|---|---|
| Several shards, placement, the gateway, cross-shard commits, handoff of a unit | M9 |
| Leading closed timestamps (§11.1.1) | M9, with placement units (N-11) |
| Copies of part of a shard; index nodes | M9 and M10. A replica here holds the whole shard |
| Durability chosen per database or per unit (§8) | M9. A replicated shard acknowledges on a majority, always (N-6) |
| Encrypting links | elektro-Q (§5, G3; architecture.md §17 Q28) |
| The runtime's roles, manifest and go-live (its `clusters.md`) | Not needed: replicas are given addresses |
| Claims that survive a failover | Not planned (N-10) |
| An end to transactions left open (§17 Q33) | The author's to rule. It matters a little more here, since a follower's readers hold back its cleanup too |

---

## 3. Rules that hold for the whole slice

The earlier slices' rules hold unchanged. In addition:

- **Only committed records are applied.** Memtables, segments, indexes, feeds and coverage never see a record that could
  still be replaced. So undoing one touches the log and nothing else.
- **Only the leader decides.** Followers apply what it decided. No outcome is worked out twice.
- **Safety never rests on clocks.** Clocks out of bounds may cost time, or let a read miss a commit another client has
  just been told of. They never lose a commit, fork the log or change what a snapshot shows.
- **The replication core is a function of its inputs.** Messages, timer ticks and finished writes go in; messages and
  writes to do come out. The same inputs give the same outputs, which is what lets the model check it.
- **One replica is a majority of one.** A single node runs the same code with nobody to wait for. There is no second
  commit path.

---

## 4. Decisions for this slice

**For the author to rule on.** The right-hand column is what I recommend. Those ruled that change architecture.md
are carried into it in W0.

| | Question | Recommended |
|---|---|---|
| **N-1** | What the slice holds. | **All of §2 in one slice,** with followers' reads last (W8), so they can be cut without touching the rest. *Alternative:* two slices, the second for membership and followers' reads. But finding 4 makes a cluster without membership changes one that cannot safely replace a disk. |
| **N-2** | The protocol, and who writes it. §15 says Raft. | **Raft, written here** (`knowledge-raft`), so that it follows the engine's rules and can be checked against the model. With two usual additions: a replica asks whether it could win before it raises the term, and a leader that hears from no majority steps down. *Rejected:* an existing Java implementation, which brings threads, reflection and its own log. |
| **N-3** | How much is proved. A published machine-checked proof of Raft (Verdi, in Coq) took about 50,000 lines; all our proofs together are 6,000. | **The protocol's safety, on a model with whole messages and atomic steps:** the network is a set of messages that may be delivered in any order, any number of times, or never. Not proved: that a leader is ever elected, and the Java itself, which is compared with the model instead. **If W0 has not proved leader completeness, stop and ask,** with exhaustive checking of small clusters as the fallback to rule on. |
| **N-4** | How a new leader stays above everything the old one served (finding 1). | **A lease that is a timestamp, in the log.** The leader commits a record saying "I serve and stamp nothing above *E*", with *E* 3 s ahead (`knowledge.replica.lease`), and renews it as it is used. A new leader finds the last *E* in its log, stamps everything above it, and starts once its own clock is past *E* + `max_offset`. This is the proved handoff rule (§11.1.4) with *H* = *E*. Snapshots are then exact whatever the clocks do. *Rejected:* a lease measured in elapsed time, which a paused process or a drifting clock can break. |
| **N-5** | How a log drops records that were never committed (finding 2). | **It appends, and the later record wins.** Each record carries its term and its index. A record at index *i* replaces everything written before it at *i* and above. Sealed segments still never change. Recovery applies what is known committed and holds the rest until the leader says. This is log format 2 and manifest format 3; today's formats are still read. *Rejected:* truncating, which would have to reopen sealed segments. |
| **N-6** | When a commit is acknowledged. §8 has levels. | **When a majority has forced it to disk.** One level. The leader sends a batch before its own force, so the two run side by side. An asynchronous commit still means not waiting for the answer. *Rejected for now:* acknowledging on the leader's force alone, which loses acknowledged commits in a failover. |
| **N-7** | How a cluster starts, grows and replaces a machine (finding 4). | **Every shard starts as one replica and grows.** An admin adds or removes one at a time; the set is in the log. A newcomer receives the log without a vote until it has caught up. Replica numbers are never used twice, and an empty directory never votes under an old number. So today's single node is already a cluster, and nothing special starts one. *Alternative:* a fixed set given in settings, simpler, but it cannot replace a lost disk safely. |
| **N-8** | How a replica far behind catches up. | **From a copy of the leader's segments,** which are immutable files, then from the log. A leader keeps log for a slow follower up to a limit (`knowledge.replica.keep`, 1 GiB); past that the follower copies. Each replica builds its own vector indexes. |
| **N-9** | What taking over costs (finding 3). | **Followers keep the leader's memory warm:** the idempotency keys, the catalog, the vector indexes and the coverage tracker are followed as records are applied, on every replica. **Expired keys are deleted,** in bounded batches like the audit's, once they are older than their window. The target is item 4's 5 s from kill to first commit, most of it the lease. |
| **N-10** | What a failover does to open work. | **It ends with the leader.** Open transactions, priority transactions and their claims, cursors and leases on embedding work are in the old leader's memory. Clients see `link lost`, as when a server restarts today. A commit whose answer was lost is settled by its key, and a stream's are sent again, as today. *Rejected:* claims in the log. The transaction holding them could not continue without its session, which is lost too. |
| **N-11** | Which closed timestamps are built (finding 5). | **Trailing only.** The leader sends its clock with every message, promising that no commit at or below it is still to come. That costs writes nothing. Leading ones move to M9, with the units that would have them. |
| **N-12** | Who may read from a follower, and how. | **Only a transaction that asks.** `TxnOptions.stale(within)` is read-only, at the newest snapshot the follower can serve, and fails over to the leader if that is older than `within`. It never misses the client's own writes, since it carries the client's floor. Everything else goes to the leader. *Rejected:* followers by default, since a reader would miss what another client was just told. |
| **N-13** | What a follower does with a client that wants the leader. | **It says where the leader is, and the client goes there.** The client is given every address. *Rejected:* passing requests on, an extra hop which M9's gateway will do better. |
| **N-14** | How replicas know each other. | **By a key shared among them,** in a file each is given (`knowledge.replica.key.file`), proved by challenge as M6's tokens are. On the end `peers`, apart from the end `clients`; a replica's message heard on the clients' end is refused. Beyond loopback, `knowledge.listen.plaintext=true` is needed as for clients: links between replicas carry the whole database, `$credential` included, and nothing encrypts them yet (G3). |
| **N-15** | Who opens the link between two replicas. | **The one with the higher number connects to the lower.** One link a pair, used both ways. A newcomer is given the others' addresses, and the others need no new setting and no restart. |
| **N-16** | Whether the shard's daemons stop sharing one `Shard`. §11.0 says M8 splits them by messages. | **No.** Replication is between runtimes and does not need it. The replica gets one more daemon beside the steps. §11.0 is corrected. |
| **N-17** | Writes and reads while a batch waits for its majority. | **The sequencer goes on.** It decides the next batch while earlier ones are out, up to 8 (`knowledge.replica.batches`), which the protocol already allows: a commit is checked against those in flight. Without this a step would hold its thread for a network round trip, and for good when the majority is gone. |
| **N-18** | Bounds. | **Item 4's 5 s, item 8's 1.1.** Commit latency and stream throughput with three replicas are measured in W9 and then bounded by the author. Three replicas on one machine share its disk, so those numbers say little about three machines, and the plan says so beside them. |

**Three that matter most:**

- **N-4** sets the length of a failover. A shorter lease takes over sooner, but an idle leader being read renews it more
  often, and each renewal is a commit.
- **N-7** is the largest piece that could be left out, and the one I would not leave out.
- **N-3** is the largest risk to the slice's length.

---

## 5. What the outside does not have yet

Found while drafting. G1 and G2 are for `vexelray-runtime`, G3 for elektro-Q.

| | What | Needed by | Until then |
|---|---|---|---|
| **G1** | **Connect ends counted at launch, and addressed.** `@Connect` is one end at one address, and what a runtime sends goes up every end that carries the topic. A replica connects to each lower-numbered one and sends each its own messages. Proposed, as `@Spawn(count)` was (its Q22): `@Connect(count = n)`, `connect.peers.count`, `connect.peers.<i>.address`, and a sender that names the end. | W5 | The simulated cluster (W2 to W4) uses no links. Nothing before W5 waits for it |
| **G2** | **A connect end with several addresses,** tried in turn, and told by a daemon to move on. A client has to find the leader. | W7 | A client given one address still works against that replica while it leads |
| **G3** | **Encryption on TCP** (§17 Q28). | A cluster over a network that is not trusted | N-14's setting. The slice is done without it, but a cluster across machines should not be recommended until it is there |

The runtime's R6b, *"a three-node cluster on loopback passes the engine's first replication test"*, is this slice's
item 4, without the gateway, which is M9's.

Not a gap, but to be guarded: a runtime with several accept ends carries the same topics on each, so a client could send
a replica's messages. The handler checks which end its peer came by (§9).

---

## 6. Design, by component

### 6.1 The proofs (`proofs/`)

**`Raft.lean`.** Replicas with a term, a vote, a log and a commit index, over a set of messages. Steps: time out, vote,
become leader, append, accept, commit, crash and restart with only what was forced, and change the set by one.

| Theorem | It says |
|---|---|
| `one_leader` | A term has at most one leader |
| `logs_match` | Two logs with a record of the same index and term are the same up to it |
| `leader_complete` | A record once committed is in the log of every later leader |
| `applied_agree` | What any two replicas have applied, one is a prefix of the other |
| `change_safe` | All of these hold across any number of single changes of the set |

**`Failover.lean`.** The commit protocol run by a succession of leaders over that log. It takes `leader_complete` as
what a new leader's log holds, and N-4's lease as *H* in `Handoff.lean`:

| Theorem | It says |
|---|---|
| `log_rises` | Commit timestamps rise along the log across leaders |
| `reads_stay` | No read served by any leader, or by a follower at a closed timestamp, is changed by a later leader's commit |
| `commit_once` | A commit resent to a new leader is not applied twice |
| `acked_seen_after` | With clocks within `max_offset`, a read at a leader that begins after an acknowledgement sees that commit, whichever leaders the two came from. A stale read (N-12) promises less |

**Counterexamples to keep,** each a theorem that the rule is needed:

- `no_lease_breaks_read`: without the lease, a new leader commits beneath a read the old one served.
- `wiped_vote_loses`: a replica that votes after losing its disk loses a committed record.
- `old_term_not_enough`: a leader that counts copies of an earlier leader's record as a majority can lose it. It must
  first commit one of its own.
- `early_decide_twice`: a new leader that decides before it has applied everything it inherited commits a resent commit
  twice.

The last two give the same rule for the engine: a new leader's first record is its own lease, and its sequencer opens
once that is committed and applied.

### 6.2 The replication core (`knowledge-raft`)

- **`Raft`** is one object with `step(Input) → Output`. Inputs: a message, a tick with the time, records to propose, and
  "forced up to *i*". Outputs: messages to send, records to append, a vote to force, "committed up to *i*", and a change
  of role. It names no file, link or clock, and depends on `knowledge-encoding` alone.
- **A follower acknowledges only what it has forced.** A vote is forced before it is sent.
- **Timers.** A leader sends at least every 100 ms (`knowledge.replica.heartbeat`). A follower that hears nothing for a
  random 1 to 2 s (`knowledge.replica.election`) asks for votes. One replica alone has no timer at all.
- **Handing over on purpose** (`transfer`), for a planned restart: the leader stops deciding, commits a last lease that
  ends at the highest timestamp it served, and tells the most advanced follower to stand. Nobody then waits out a lease.

### 6.3 The log and the store (`knowledge-storage`)

- **Log format 2.** Each record begins with its index and term. Beside `COMMIT` there are two new types: `LEASE` (*E*,
  and the leader) and `MEMBERS` (the set of replicas).
- **`LogRecovery`** reads in file order and lets a later record at index *i* drop those at *i* and above (N-5). It
  answers what is known committed, and the rest apart.
- **Manifest format 3** adds what the dropped log would have said: the index and term covered, the last lease, the
  members, and this replica's number.
- **The vote** (term, and for whom) is a small file, replaced whole and synced as the manifest is.
- **`VersionStore`** gains `append` without applying, as now, plus `applyUpTo(index)`. A flush covers applied records
  only, which they are by construction.
- **Positions stay local.** `LogPosition` is a place in this replica's files, and differs between replicas. Whatever
  crosses a link uses the index. `FeedLog` and the vector indexes' catch-up read the log again, so both must skip
  records that were replaced or are not yet committed.
- **Today's store** (log format 1) opens as a cluster of one. Its records count as committed in term 0, and the next
  manifest is format 3. Older builds then refuse it, as they should.

### 6.4 Leading and following (`knowledge-txn`)

- **`Shard`** splits what `open` builds today into two parts. **What every replica has:** the store, the catalog, the
  indexes, the vector and coverage trackers, feeds, the flusher and the compactor. **What only a leader has:** the
  sequencer, the timestamp cache, claims, the ID generator, and the steps that write rows: the index builder, the
  audit's pruning and the keys' cleanup.
- **`lead(E)`** builds the second part from the first, as `open` does after recovery: the cache's low-water mark at the
  lease, the clock above it, the generator resumed from its replicated reservation, and builds picked up from `$build`.
  The generator's number belongs to the shard, so it does not change.
- **`follow()`** drops it. Everything queued fails as `NotLeader`, and open transactions end (N-10).
- **`Sequencer.publish`** is cut in two. The step appends a batch, hands it to the core and returns. When the core says
  it is committed, the batch is applied and its outcomes, refusals included, are answered. `publish` already removes
  only the batch it applied from what is in flight.
- **The lease** is asked for as the generator's reservation is: used up to half, it is renewed in the next force. A read
  or a stamp above *E* waits for the renewal. An idle shard that nobody reads renews nothing, and the first read after
  that waits for one commit.

### 6.5 Following and catching up (`knowledge-shard-runtime`)

- **A `Replicator` daemon** hosts the core: it hears peers and ticks, does what the core asks, and answers. On a
  follower it writes the log; on the leader the sequencer's daemon does. The writer passes from one to the other as the
  role changes, never shared.
- **Copying the store** (N-8). The leader holds a set of segments as a reader does, sends the files in pieces, and
  then their manifest. The newcomer checks every checksum, puts them in place, and asks for the log from there.
  Compaction may finish meanwhile; the held files stay until sent.
- **Administration:** `Security`'s neighbour, `Replicas`, for `ADMIN`: list them with role, position and lag; add,
  remove, transfer. Recorded in `$audit`.
- **`ShardStatus`** says the role and the term, so the `Supervisor` prints a failover.

### 6.6 Sessions on a follower

- **A follower accepts clients.** It answers logins from the replicated credentials, stale reads, and otherwise
  `NotLeader` with the leader's address. A role dropped or a token revoked takes effect there once the record arrives,
  normally within a heartbeat.
- **Its audit records** cannot be written locally. They are sent to the leader, which writes them. While there is no
  leader they are held up to a bound, past which the follower refuses logins rather than let one go unrecorded.
- **A stale read** takes its snapshot at the follower's closed timestamp, or waits for the client's floor if that is
  higher. It is served from the store with no timestamp cache, since nothing can be written beneath it.

### 6.7 The client (`knowledge-client`)

- **`KnowledgeClient.connect("tcp:a:7400,tcp:b:7400,tcp:c:7400", credentials)`.** It tries them in turn, and follows
  `NotLeader`. A lost leader is a lost link: C-6's settling and resending carry over unchanged, against the new leader.
- **A second link** to a follower opens the first time a stale transaction is asked for.
- **How long it keeps trying** is each call's deadline, as now.

### 6.8 The simulated cluster (`knowledge-testkit`)

- **`Cluster`** runs any number of replicas on one thread, from one seed: their steps, their files (`FaultyFileIO`),
  their clocks (each with its own offset and rate) and the links between them, which drop, delay, repeat, reorder and
  partition. A failure prints its seed, and the seed repeats it.
- **What it checks after every step:** at most one leader a term, logs that match, and what is applied never changing.
  **At the end:** the history checkers, and every acknowledged commit present once.
- **Planted faults** it must catch: a vote sent before it is forced, an acknowledgement before the force, a lease
  ignored, a wiped replica voting, a new leader deciding early.

---

## 7. Modules

| Module | What it gains |
|---|---|
| `knowledge-raft` (new) | The core and its message records. No threads, files or links |
| `knowledge-storage` | Log format 2, manifest format 3, the vote file, copying segments out and in |
| `knowledge-txn` | `lead` and `follow`; the two halves of `publish`; the lease; the keys' cleanup; stale snapshots |
| `knowledge-shard` | The engine over a shard that may be following; `Replicas` |
| `knowledge-shard-runtime` | `Replicator`; `Sessions` on a follower; settings |
| `knowledge-shard-replica` | The accept end `peers`, and the counted connect ends |
| `knowledge-wire` | Messages between replicas; `NotLeader`; administration; the stale option |
| `knowledge-client` | Several addresses; following the leader; the second link |
| `knowledge-testkit` | `Cluster` |
| `proofs` | `Raft.lean`, `Failover.lean`, and both in `Differential.lean` |

---

## 8. Test plan

- **The model:** `RaftDifferentialTest` runs random schedules through the Java core and the model. Like
  `DifferentialTest` it needs the Lean toolchain and is skipped by `mvn verify`. It is run by hand at every step
  that touches the core or the sequencer, and the step says so.
- **`RaftTest`:** the published hard cases, each by name.
- **`ClusterTest`** (item 3): random seeds under every fault, on three and five replicas, with the planted faults.
- **`LogReplacedTest`:** records replaced across segment boundaries, a crash at every write, and reading today's format
  from stored files.
- **`FailoverTest`** (items 4 and 5): real processes, killed, paused and cut off.
- **`FollowerReadTest`** (item 6), against the leader's rows at the same snapshot.
- **`MembersTest`** (item 7).
- **The slice 1 to 6 suites once more,** each engine a client of three replicas whose leader is moved during the run.
- **Latency:** `CommitLatencyTest` and `StreamThroughputTest`, before and after with one replica (item 8), and with
  three (N-18).

Long runs take a size by a system property and default to about a minute.

---

## 9. Architecture guards (`knowledge-architecture`)

1. `knowledge-raft` names no `FileIO`, `PhysicalClock`, link or thread.
2. Only the `Raft` core's output applies a record: nothing but the replica's own step calls `VersionStore.apply`.
3. Every handler of a message between replicas checks the end its peer came by.
4. Every `Wire.UP` record is in `Requests.PRIVILEGE`, as now, and says whether a follower may answer it.

Each is shown red on a planted violation.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`.

| Step | What | Shown by |
|---|---|---|
| **W0** | The rulings on §4 carried into architecture.md. `Raft.lean`, `Failover.lean`, the counterexamples | `lake build`, no `sorry`, standard axioms only |
| **W1** | Log format 2, manifest format 3, the vote file; reading today's; cleanup of expired keys | `LogReplacedTest`; the crash suite; item 9's first half |
| **W2** | `knowledge-raft`, with elections, replication and the simulated network | `RaftTest`, `RaftDifferentialTest` |
| **W3** | The shard in two parts; `publish` in two halves; the lease; one replica through the new path | Every existing suite; item 8 |
| **W4** | Replicated shards in the simulated cluster: taking over, stepping down, copying segments | `ClusterTest`; item 3 |
| **W5** | `Replicator`, links between replicas and their key, on daemons (needs G1) | Three runtimes in one JVM pass the suites |
| **W6** | Adding, removing and transferring; administration and the audit | `MembersTest`; item 7 |
| **W7** | The client follows the leader (needs G2); real processes | `FailoverTest`; items 4 and 5 |
| **W8** | Followers' reads and sessions | `FollowerReadTest`; item 6 |
| **W9** | Native; the numbers (N-18) | Items 8 and 10 |
| **W10** | architecture.md, features.md and building.md say what was built (§6.2, §8, §9, §11.0, §11.1.1, §14, §15, §16.1) | The docs say what was built |

W1 and W2 need nothing from each other. G1 and G2 are changes to `vexelray-runtime`, and can be made any time before W5
and W7.

---

## 11. Risks

- **The proof of Raft may not fit** (N-3). It is first so that this is known before anything depends on it.
- **`publish` in two halves touches every commit.** W3 changes the single node's path with no replica yet, so that a
  fault or a slowdown there is found alone. Slice 6 found its slowdown only once data was flushed, so item 8 is
  measured with flushed data too.
- **A forced record that is damaged later looks like a torn write.** Recovery drops the end of the last segment from the
  first bad record (slice 1). On a replica that means forgetting what it acknowledged, which is finding 4 in small. The
  model assumes a disk keeps what it forced. Telling the two apart needs the forced position kept somewhere else, and is
  left open.
- **Three replicas do three times the work:** every one flushes, merges and builds vector indexes.
- **A long pause looks like a death.** A stopped process may lead no longer when it wakes. The lease makes that
  safe, but on a loaded machine elections could come too often. The 1 to 2 s is a guess, to be tuned in W7.
- **Two replicas are worse than one:** a majority of two is both, so either failing stops writes. `add` should say so.
- **Mixed versions.** Replacing a build one replica at a time needs replicas of two builds to understand each other. The
  messages declare their compatibility as the wire does, but nothing here tests a rolling upgrade across a format
  change.

---

## 12. After this slice

**M9** spreads the data: placement units and their directory, several shards, the gateway, ownership handoff,
cross-shard commits and leading closed timestamps. It builds on this slice's lease, which is the handoff rule applied
to a whole shard, and on its copies, which M9 filters to some units.
