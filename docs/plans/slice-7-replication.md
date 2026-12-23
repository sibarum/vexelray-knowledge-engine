# Slice 7: replication

Status: **ruled 2026-12-22.** The author ruled on N-3, N-4 and N-7, asked for N-10, N-13 and N-19, and accepted the rest
as recommended. W0 to W8 are done (§13), but for trying nginx by hand (item 11).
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
   acknowledged, so a commit held by two of three could be lost with one failure. It has to be
   given a copy of a good replica first.
5. **Leading closed timestamps need placement units (N-11).** The roadmap puts them in M8. A lead is set per unit, for
   reference data that is rarely written, and units arrive in M9. With one unit per shard, every commit would wait.
6. **The runtime cannot yet address several connect ends (§5, G1).** What a runtime sends goes up every connect end that
   carries the topic, and the number of ends is fixed when it is compiled. A leader has to send each follower its own
   part of the log.

**Asked by the author, and found not to hold today:** a proxy or an unreliable network in front of the server.

7. **A link that dies silently is never noticed (§5, G4).** elektro-Q's TCP transport sends nothing on an idle link. A
   proxy closes idle links after its own limit, often a minute or a few. If a machine or a router vanishes without
   closing, neither side learns of it, and a client's calls each wait out their 60 s.
8. **Any dropped link ends everything open on it (N-10).** Behind a proxy that happens for reasons that have nothing to
   do with the database. A priority transaction an hour in is lost to a dropped connection.

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards with this slice's rules (§9), each
   shown red on a planted violation.
2. **Proved first.** The theorems of §6.1 are proved, with no `sorry` and only the standard axioms, and every earlier
   one still holds.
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
7. **A disk is replaced, offline.** A single node's store is formed into three replicas; one's disk is wiped, and it
   refuses to start, saying why; the cluster is stopped, formed again and started. No acknowledged commit is lost, and
   the tool refuses to form from a replica that lacks some. A replica that was only down for long catches up by itself,
   from a copy of the segments.
8. **One replica costs what it did.** With no copies, a lone commit and a 10,000 micro-commit stream take at most 1.1
   times as long as before the slice, by the medians of alternating rounds. Nothing runs while the shard is idle.
9. **A store of today's format opens,** keeps its rows, and can then grow replicas.
10. **Native.** `mvn -Pnative verify` passes with empty reachability config: the native server binary as three
    processes, the native client binary against them, and a kill of the leader.
11. **Behind a proxy.** Items 4 and 6 pass with every client going through one TCP proxy address, which knows only
    whether each port accepts connections. Once with a small proxy of the tests' own, which also drops, stalls and cuts
    idle links; and once, by hand, with HAProxy and with nginx, their configurations kept in the docs.
12. **A dropped link costs a pause.** Links are cut at random points under interactive and priority transactions,
    queries and streams. All carry on, nothing is applied twice, and a client gone for longer than 30 s leaves nothing
    behind. A silently dead link is noticed within 30 s.
13. **The log explains itself.** For each case in §6.8, a test causes it and finds the line, with its cause and the
    setting it names. A failover's line adds up to the time the clients saw.

---

## 2. Scope

**In:**

- **`knowledge-raft`:** elections and log replication, as a library with no thread, clock, file or link of its own.
- **Resilience:** sessions that outlive a dropped link, `Engine.run`, and noticing dead links.
- **Running behind a TCP proxy.**
- **Logging** of what replication does and what it waits for.
- **The offline tool** that forms a cluster.
- **The log and manifest formats** that carry terms and indexes, and the reading of today's.
- **Leading and following** in a shard: what runs only on the leader, taking over, and stepping down.
- **The leader's lease,** as a timestamp the log holds.
- **Catching up** a replica that was down for long, by copying segments.
- **Followers' reads** at a closed timestamp.
- **The client** finding the leader, and following it when it changes.
- **Links between replicas,** and how replicas know each other.
- **Deleting expired idempotency keys.**
- **The proof of §6.1,** and a simulated cluster in the testkit.

**Out, and where it goes:**

| Not in slice 7 | Where |
|---|---|
| Several shards, placement, the gateway, cross-shard commits, handoff of a unit | M9 |
| Leading closed timestamps (§11.1.1) | M9, with placement units (N-11) |
| Copies of part of a shard; index nodes | M9 and M10. A replica here holds the whole shard |
| Durability chosen per database or per unit (§8) | M9. A replicated shard acknowledges on a majority, always (N-6) |
| Encrypting links | elektro-Q (§5, G3; architecture.md §17 Q28) |
| The runtime's roles, manifest and go-live (its `clusters.md`) | Not needed: replicas are given addresses |
| Open transactions and claims that survive the death of their leader | Not planned (N-10) |
| Adding or removing a replica while the database runs | Later, if downtime for it proves a burden (N-7) |
| Proxies that speak HTTP rather than TCP | Not planned. The protocol is not HTTP |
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
  writes to do come out. The same inputs give the same outputs, which is what lets a simulated failure be repeated.
- **Nothing slow is silent.** Whatever makes a client wait for longer than it should is logged with its cause.
- **One replica is a majority of one.** A single node runs the same code with nobody to wait for. There is no second
  commit path.

---

## 4. Decisions for this slice

**All ruled** (the author, 2026-12-22): N-3, N-4 and N-7 in their own words, the rest as recommended. They are carried
into architecture.md (§8, §11, §17 Q34).

| | Question | Ruled |
|---|---|---|
| **N-1** | What the slice holds. | **All of §2 in one slice,** with followers' reads last (W9), so they can be cut without touching the rest. |
| **N-2** | The protocol, and who writes it. §15 says Raft. | **Raft as published, written here** (`knowledge-raft`), so that it follows the engine's rules. With two usual additions: a replica asks whether it could win before it raises the term, and a leader that hears from no majority steps down. *Rejected:* an existing Java implementation, which brings threads, reflection and its own log. |
| **N-3** | How much is proved. | **Ruled (2026-12-22): Raft is not proved again.** Its safety is established, and our use of it is ordinary. What is ours alone is proved: a commit protocol whose leader changes, with N-4's lease (§6.1). That is small, and builds on `Handoff.lean`. The Java core is checked by the simulated cluster, not against a model. |
| **N-4** | How a new leader stays above everything the old one served (finding 1). | **Ruled (2026-12-22): a lease that is a timestamp, in the log, of 3 s,** with logging that says where the time went and what to change (N-19). The leader commits a record saying "I serve nothing above *E*", with *E* 3 s ahead (`knowledge.replica.lease`), and renews it as it is used. A new leader finds the last *E* in its log, and commits nothing until its own clock is past *E* + `max_offset`. *Found by the proof (W0):* *E* need bound only reads and closed timestamps, not commit stamps, so a commit never waits for a renewal. Snapshots are then exact whatever the clocks do. |
| **N-5** | How a log drops records that were never committed (finding 2). | **It appends, and the later record wins.** Each record carries its term and its index. A segment beginning at index *i* replaces everything written before it at *i* and above. Sealed segments still never change. Recovery applies what is known committed and holds the rest until the leader says. This is log format 2 and manifest format 3; today's formats are still read. *Rejected:* truncating, which would have to reopen sealed segments. |
| **N-6** | When a commit is acknowledged. §8 has levels. | **When a majority has forced it to disk.** One level. The leader sends a batch before its own force, so the two run side by side. An asynchronous commit still means not waiting for the answer. *Rejected for now:* acknowledging on the leader's force alone, which loses acknowledged commits in a failover. |
| **N-7** | How a cluster is formed, and how a machine is replaced (finding 4). | **Ruled (2026-12-22): offline,** as a tool run while the database is stopped. The set of replicas is fixed while it runs. A replica whose directory is empty, or belongs to another forming, refuses to start and says what to do. One of three lost for good leaves the other two serving, so the downtime can be chosen. The tool is §6.5. |
| **N-8** | How a replica far behind catches up. | **From a copy of the leader's segments,** which are immutable files, then from the log. A leader keeps log for a slow follower up to a limit (`knowledge.replica.keep`, 1 GiB); past that the follower copies. Each replica builds its own vector indexes. |
| **N-9** | What taking over costs (finding 3). | **Followers keep the leader's memory warm:** the idempotency keys, the catalog, the vector indexes and the coverage tracker are followed as records are applied, on every replica. **Expired keys are deleted,** a few beside each force, once they are older than their window. The target is item 4's 5 s from kill to first commit, most of it the lease. |
| **N-10** | What survives a dropped link, a restart and a failover. **The author, 2026-12-22:** open work and resilience are important. The draft ended all open work with its link, as today. | **Three layers.** **(a) As today:** a commit whose answer was lost is settled by its key, and a stream's are sent again, now against whichever replica leads. **(b) New: a dropped link no longer ends a session.** The leader keeps it for 30 s (`knowledge.session.resume`). A client back in that time carries on with its open transactions, priority ones included, its cursors and its queries. **(c) New: `Engine.run(options, work)`** runs a transaction and runs it again after a conflict, a restart or a failover, until a time limit. It never repeats one that may have committed. **What still ends:** a transaction open when its *leader* dies. Its writes so far are only in that process's memory. *Rejected:* replicating open transactions, which would send every write twice for something `run` does again. |
| **N-11** | Which closed timestamps are built (finding 5). | **Trailing only.** The leader sends its clock with every message, promising that no commit at or below it is still to come. That costs writes nothing. Leading ones move to M9, with the units that would have them. |
| **N-12** | Who may read from a follower, and how. | **Only a transaction that asks.** `TxnOptions.stale(within)` is read-only, at the newest snapshot the follower can serve, and fails over to the leader if that is older than `within`. It never misses the client's own writes, since it carries the client's floor. Everything else goes to the leader. *Rejected:* followers by default, since a reader would miss what another client was just told. |
| **N-13** | How a client, or a proxy in front, finds the leader. | **The port `clients` is open only on the leader.** A follower refuses the connection. So a TCP proxy with its ordinary "can I connect" check sends everyone to the leader, knowing nothing of us, and a client given every address moves to the next. A second port, `readers`, is open on every replica that can serve stale reads. §6.7 says what a proxy must do. *Rejected:* the draft's redirect, since a client behind a proxy cannot reach the address it would be told; and passing requests on, an extra hop. |
| **N-14** | How replicas know each other. | **By a key shared among them,** in a file each is given (`knowledge.replica.key.file`), proved by challenge as M6's tokens are. On an end of their own, `peers`; a replica's message heard on any other end is refused. Beyond loopback, `knowledge.listen.plaintext=true` is needed as for clients: links between replicas carry the whole database, `$credential` included, and nothing encrypts them yet (G3). A tunnel between machines does, and then each replica listens on loopback only. |
| **N-15** | Who opens the link between two replicas. | **The one with the higher number connects to the lower.** One link a pair, used both ways. Replicas talk to each other directly, never through the proxy. |
| **N-16** | Whether the shard's daemons stop sharing one `Shard`. §11.0 says M8 splits them by messages. | **No.** Replication is between runtimes and does not need it. The replica gets one more daemon beside the steps. §11.0 is corrected. |
| **N-17** | Writes and reads while a batch waits for its majority. | **The sequencer goes on.** It decides the next batch while earlier ones are out, up to 8 (`knowledge.replica.batches`), which the protocol already allows: a commit is checked against those in flight. Without this a step would hold its thread for a network round trip, and for good when the majority is gone. |
| **N-18** | Bounds. | **Item 4's 5 s, item 8's 1.1.** Commit latency and stream throughput with three replicas are measured in W10 and then bounded by the author. Three replicas on one machine share its disk, so those numbers say little about three machines, and the plan says so beside them. |
| **N-19** | What is logged when replication is slow or changes hands (asked for with N-4). | **Every change and every wait worth noticing, with its cause, its cost and the setting that bears on it** (§6.8). Libraries report events as values; the daemon logs them, through the same `Log` the runtime uses. Repeats are counted, not repeated. *Replicas* shows the same facts on demand. |

**Two that change what is there today:**

- **N-10** (b) changes what slices 5 and 6 decided: a lost link no longer ends a transaction at once. A client that is
  gone for good holds its claims for 30 s longer.
- **N-13** gives a server two client ports, one for the leader and one for stale reads. That is what makes an ordinary
  proxy enough.

---

## 5. What the outside does not have yet

Found while drafting. All but G3 are for `vexelray-runtime`; G3 is for elektro-Q.

| | What | Needed by | Until then |
|---|---|---|---|
| **G1** | **Connect ends counted at launch, and addressed.** `@Connect` is one end at one address, and what a runtime sends goes up every end that carries the topic. A replica connects to each lower-numbered one and sends each its own messages. Proposed, as `@Spawn(count)` was (its Q22): `@Connect(count = n)`, `connect.peers.count`, `connect.peers.<i>.address`, and a sender that names the end. | W5 | The simulated cluster (W2 to W4) uses no links. Nothing before W5 waits for it |
| **G2** | **A connect end with several addresses,** tried in turn, with its longest backoff a setting. It is 5 s today, which could by itself use up item 4's 5 s. | W7 | A client behind a proxy needs one address only |
| **G4** | **Liveness on a link.** Both ends send a small message when idle (every 10 s), and give up a link that has said nothing for 30 s. elektro-Q's UDP layer does this already; TCP does not. It also keeps proxies from closing idle links. | W6 | Dead links are noticed only by a call's own deadline |
| **G5** | **An accept end that a daemon opens and closes.** Today an accept end listens from the runtime's start to its close. `clients` must listen only while the replica leads. A proxy's probe, which connects and leaves without a word, must not be reported as a fault. | W7 | Nothing before W7 waits for it |
| **G3** | **Encryption on TCP** (§17 Q28). | A cluster over a network that is not trusted | N-14's setting. The slice is done without it, but a cluster across machines should not be recommended until it is there |

The runtime's R6b, *"a three-node cluster on loopback passes the engine's first replication test"*, is this slice's
item 4, without the gateway, which is M9's.

Not a gap, but to be guarded: a runtime with several accept ends carries the same topics on each, so a client could send
a replica's messages. The handler checks which end its peer came by (§9).

---

## 6. Design, by component

### 6.1 The proofs (`proofs/`)

**`Failover.lean`,** and nothing else (N-3). The commit protocol run by a succession of leaders over one log. It takes
from Raft, unproved here, that a committed record is in every later leader's log, and that only the latest leader adds
to what is committed. A replaced leader is never told, and goes on acting in the model:

| Theorem | It says |
|---|---|
| `log_rises` | Commit timestamps rise along the log across leaders |
| `reads_stay` | No read served by any leader, or by a follower at a closed timestamp, is changed by a later leader's commit |
| `commit_once` | A commit resent to a new leader is not applied twice |
| `acked_seen_after` | With clocks within `max_offset`, a read at a leader that begins after an acknowledgement sees that commit, whichever leaders the two came from. A stale read (N-12) promises less |

**Two counterexamples to keep,** each a theorem that the rule is needed:

- `no_lease_breaks_read`: without the lease, a new leader commits beneath a read the old one served.
- `early_decide_twice`: a new leader that decides before it has applied everything it inherited commits a resent commit
  twice.

So a new leader's first record is its own lease, and its sequencer opens once that is committed and applied. That is
also Raft's own rule, that a leader commits a record of its term before it counts earlier ones as committed.

**What the model asks of the code,** beyond N-4's row. W3 and W4 build to these:

- **The leases to wait out are all those of earlier terms in the new leader's log,** committed or not.
- **A new leader's clock starts at or above the highest commit stamp in its log,** as recovery does today.
- **A leader serves a read only under a lease it knows to be committed,** and with none of its own batches in flight at
  or below it.
- **A closed timestamp carries the length of the leader's log when it was made.** A follower serves beneath it only once
  it has applied that much.
- **A leader that has not opened refuses reads too,** not only commits.

### 6.2 The replication core (`knowledge-raft`)

- **`Raft`** is one object with `step(Input) → Output`. Inputs: a message, a tick with the time, records to propose, and
  "forced up to *i*". Outputs: messages to send, records to append, a vote to force, "committed up to *i*", and a change
  of role. It names no file, link or clock, and depends on nothing but the JDK.
- **A follower acknowledges only what it has forced.** A vote is forced before it is sent.
- **Timers.** A leader sends at least every 100 ms (`knowledge.replica.heartbeat`). A follower that hears nothing for a
  random 1 to 2 s (`knowledge.replica.election`) asks for votes. One replica alone has no timer at all.
- **Handing over on purpose** (`transfer`), for a planned restart: the leader stops deciding, commits a last lease that
  ends at the highest timestamp it served, and tells the most advanced follower to stand. Nobody then waits out a lease.
  *Found in W1:* the proof has a new leader wait out every earlier lease, so a last, shorter one does not yet release
  it. *Built in W7* at the cost of the lease, with no last one: the proof stands as it is (§13).

### 6.3 The log and the store (`knowledge-storage`)

- **Log format 2.** Each record begins with its index and term. Beside `COMMIT` there is one new type, `LEASE`: *E*, and
  the leader.
- **`LogRecovery`** reads in file order and lets a segment that begins at index *i* drop the records before it at *i*
  and above (N-5). It answers the log as it stands. Which of it is known committed is for the store to say (W4).
- **Manifest format 3** adds what the dropped log would have said: the index and term covered, and the last lease. It
  also holds what the tool wrote: the forming's identity, the set of replicas, and this one's number.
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

### 6.5 Following, catching up, and forming (`knowledge-shard-runtime`, `knowledge-server`)

- **A `Replicator` daemon** hosts the core: it hears peers and ticks, does what the core asks, and answers. On a
  follower it writes the log; on the leader the sequencer's daemon does. The writer passes from one to the other as the
  role changes, never shared.
- **Copying the store** (N-8). The leader holds a set of segments as a reader does, sends the files in pieces, and
  then their manifest. The follower checks every checksum, puts them in place, and asks for the log from there. It
  keeps its number and its vote, since its disk was never lost. Compaction may finish meanwhile; the held files stay
  until sent.
- **Administration:** `Security`'s neighbour, `Replicas`, for `ADMIN`: list them with role, position and lag, and
  hand over the lead for a planned restart. Recorded in `$audit`.
- **The tool** (N-7), in the server's binary, on a stopped store:
  - **`--replicas=show`** prints a line for a directory: its forming, number, and how far its log goes.
  - **`--replicas=form`** makes the directory it is run on the start of a new cluster: a new identity, and the new set
    of replicas. It is given the `show` lines of the old one's replicas. It refuses unless they are a majority of the
    old set and none is further along than this one, since an acknowledged commit might then be missing. `--accept-loss`
    overrides that, for when the majority is gone for good, and says what may be missing.
  - **The directory is then copied** to every machine of the set, by any means, and **`--replicas=adopt`** gives each
    copy its number.
  - Growing a single node to three, replacing a disk and shrinking are all this one procedure.
  - Replicas of different formings refuse each other, so an old machine switched on again cannot join by mistake.
- **`ShardStatus`** says the role and the term, so the `Supervisor` prints a failover.

### 6.6 Sessions

**Outliving a link** (N-10 b), on the leader:

- **A session has a name only its client knows,** given at login. A client that reconnects logs in again and names it,
  and is given it back if the role is the same.
- **Requests are numbered, and the last replies are kept** until the client says it has them. After a reconnection the
  client sends again whatever went unanswered. The server runs what it had not seen, and repeats the reply to what it
  had. So a write is never done twice within its transaction.
- **After 30 s without its client** (`knowledge.session.resume`) the session ends as it does today. A client that closes
  ends it at once.
- **It counts against its role's limits** meanwhile, and `priorities()` shows a priority transaction whose client is
  away. An admin can still end it.
- **On another replica, or after a restart, the session is not known.** Its open transactions then fail with a reason
  that says so, and `Engine.run` begins again.

**On a follower:**

- **It accepts clients at `readers` only.** It answers logins from the replicated credentials, and stale reads. Anything
  else is refused, naming the port that serves it. A role dropped or a token revoked takes effect there once the record
  arrives, normally within a heartbeat.
- **Its audit records** cannot be written locally. They are sent to the leader, which writes them. While there is no
  leader they are held up to a bound, past which the follower refuses logins rather than let one go unrecorded.
- **A stale read** takes its snapshot at the follower's closed timestamp, or waits for the client's floor if that is
  higher. It is served from the store with no timestamp cache, since nothing can be written beneath it.

### 6.7 The client, and a proxy in front (`knowledge-client`)

- **Addresses.** `KnowledgeClient.connect("tcp:a:7400,tcp:b:7400,tcp:c:7400", credentials)` tries them in turn until one
  accepts, which is the leader. Behind a proxy it is one address.
- **A second link,** to `readers`, opens the first time a stale transaction is asked for. Its addresses are a setting.
- **`Engine.run(options, work)`** begins a transaction, gives it to `work`, and commits. After a conflict, a lost
  session or a deadline it waits a little, longer each time, and starts again from the beginning. If a commit's answer
  was lost, it settles the key first, and goes again only if the commit was not applied. If that cannot be known, it
  throws and says so. `work` must therefore do nothing outside the engine that it cannot do twice.
- **How long it keeps trying** is each call's deadline, or `run`'s time limit.

**What a proxy must do:**

| | |
|---|---|
| **Pass TCP through** | HAProxy with `mode tcp`, nginx with `stream`, a cloud's network load balancer. One that expects HTTP will not work |
| **Send clients to the replica whose port accepts** | The ordinary TCP check, or trying the next when one refuses. How soon it notices adds to a failover, so check about every second |
| **Allow idle links longer than 10 s** | G4 sends something every 10 s |
| **Use a second address for `readers`** | Any replica will do, so it may spread them |
| **Stay out of the links between replicas** | They address each other directly (N-15) |

Two cautions, for the docs. A proxy on the server's own machine lets the server listen on loopback, so its check for
plain TCP passes even if the proxy accepts clients from anywhere: **the way from the client to the proxy is still not
encrypted.** And a proxy that ends TLS needs something at the client's end that begins it, until G3.

### 6.8 What is logged (`knowledge-shard-runtime`)

The core and the shard report events as values. The `Replicator` logs them, one line each, with the numbers first and
then, where there is something to be done, a sentence that says what. The engine logs nothing of its own today beyond
the `Supervisor`'s lines.

| When | The line says | And suggests |
|---|---|---|
| **A failover** | Who leads now, in which term, why the last stopped, and where the time went: noticing, electing, waiting out the lease, applying, opening | The largest part's setting: `election`, `lease`, or what made applying slow |
| **A lease wait** | A read waited for a renewal, for how long | Often: a slow disk or follower, or a lease too short for them |
| **A slow majority** | Batches wait over 100 ms (`knowledge.replica.slow`); which replica is slow, and whether it is its disk or the network | That machine's disk or link |
| **A follower falling behind** | How far, in records and time, and whether it is gaining | Before it passes `keep`, that a copy of the segments is coming |
| **Too many elections** | Three in a minute, with who asked and why | If the leader was only paused, a longer `election`; the pause is measured and given |
| **Clocks apart** | A replica's offset passes half of `max_offset` | Time synchronisation on that machine |
| **No majority** | Writes have stopped, which replicas are missing and since when | What to start, or the tool |
| **A replica that may not start** | Its directory is empty, or of another forming | The tool's commands, in full |
| **Sessions coming back often** | How many links a minute dropped and resumed, and how long they had been idle | If always after the same time, a proxy's idle limit |

A line that would repeat is held and counted, at most one of a kind every 10 s. On the client, a call that has waited 5
s for a leader logs that it is waiting and what it has tried.

### 6.9 The simulated cluster (`knowledge-testkit`)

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
| `knowledge-api` | `Engine.run`; the stale option; `Replicas` |
| `knowledge-storage` | Log format 2, manifest format 3, the vote file, copying segments out and in |
| `knowledge-txn` | `lead` and `follow`; the two halves of `publish`; the lease; the keys' cleanup; stale snapshots |
| `knowledge-shard` | The engine over a shard that may be following; `Replicas` |
| `knowledge-shard-runtime` | `Replicator`; the log's lines; sessions that outlive a link; `Sessions` on a follower; settings |
| `knowledge-shard-replica` | The accept ends `peers` and `readers`, and the counted connect ends |
| `knowledge-server` | The offline tool |
| `knowledge-wire` | Messages between replicas; resuming a session; administration; the stale option |
| `knowledge-client` | Several addresses; resuming; `run`; the second link |
| `knowledge-testkit` | `Cluster`, and the tests' proxy |
| `proofs` | `Failover.lean` |

---

## 8. Test plan

- **`DifferentialTest`,** as it is, by hand at every step that touches the sequencer, since `mvn verify` skips it. The
  step says it was run.
- **`RaftTest`:** the published hard cases, each by name.
- **`ClusterTest`** (item 3): random seeds under every fault, on three and five replicas, with the planted faults.
- **`LogReplacedTest`:** records replaced across segment boundaries, a crash at every write, and reading today's format
  from stored files.
- **`FailoverTest`** (items 4 and 5): real processes, killed, paused and cut off.
- **`FollowerReadTest`** (item 6), against the leader's rows at the same snapshot.
- **`FormTest`** (item 7), and each refusal of the tool.
- **`ResumeTest`** (item 12): links cut at every point of a request, in process, over links and through the proxy.
- **`RunTest`:** `Engine.run` under conflicts, kills and lost answers; its counter ends at the number of successes.
- **`ProxyTest`** (item 11), and **`LoggedTest`** (item 13).
- **The slice 1 to 6 suites once more,** each engine a client of three replicas whose leader is moved during the run.
- **Latency:** `CommitLatencyTest` and `StreamThroughputTest`, before and after with one replica (item 8), and with
  three (N-18).

Long runs take a size by a system property and default to about a minute.

---

## 9. Architecture guards (`knowledge-architecture`)

1. `knowledge-raft` names no `FileIO`, `PhysicalClock`, link or thread.
2. Only the `Raft` core's output applies a record: nothing but the replica's own step, and the sequencer it hands its
   lead to, calls `VersionStore.apply`.
3. Every handler of a message between replicas checks the end its peer came by.
4. Every `Wire.UP` record is in `Requests.PRIVILEGE`, as now, and says whether a follower may answer it.

Each is shown red on a planted violation.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`.

| Step | What | Shown by |
|---|---|---|
| **W0** | The rulings on §4 carried into architecture.md. `Failover.lean`, its counterexamples | `lake build`, no `sorry`, standard axioms only |
| **W1** | Log format 2, manifest format 3, the vote file; reading today's; cleanup of expired keys | `LogReplacedTest`; the crash suite; item 9's first half |
| **W2** | `knowledge-raft`, with elections, replication and the simulated network | `RaftTest`; the simulation's checks on the core alone |
| **W3** | The shard in two parts; `publish` in two halves; the lease; one replica through the new path | Every existing suite; item 8 |
| **W4** | Replicated shards in the simulated cluster: taking over, stepping down, copying segments | `ClusterTest`; item 3 |
| **W5** | `Replicator`, links between replicas and their key, on daemons (needs G1); the offline tool; the log's lines | Three runtimes in one JVM pass the suites; `FormTest`, `LoggedTest`; items 7 and 13 |
| **W6** | Sessions that outlive a link; `Engine.run` (needs G4) | `ResumeTest`, `RunTest`; item 12 |
| **W7** | The port only the leader opens (needs G5), the client's addresses (G2), handing over; real processes | `FailoverTest`; items 4 and 5 |
| **W8** | The proxy: the tests' own, then HAProxy and nginx | `ProxyTest`; item 11 for writes |
| **W9** | Followers' reads and sessions; `readers` through the proxy | `FollowerReadTest`; item 6 and the rest of 11 |
| **W10** | Native; the numbers (N-18) | Items 8 and 10 |
| **W11** | architecture.md, features.md and building.md say what was built (§6.2, §7.3, §8, §9, §11.0, §11.1.1, §14, §15, §16.1), with how to run behind a proxy and how to replace a disk | The docs say what was built |

W1, W2 and W6 need nothing from each other. **W6 is useful with a single node,** behind a proxy or not, so it can be
done first if that is wanted sooner. The changes to `vexelray-runtime` can be made any time before the steps that need
them.

---

## 11. Risks

- **Our Raft is checked by simulation, not proved** (N-3). The simulation is only as good as the faults it makes, so the
  planted faults of §6.9 are what show it can see. The published hard cases are tests by name.
- **Resuming a session touches every request.** Each needs a number and a kept reply. A streamed answer, such as a
  page of rows, may be large to keep; only the last of each cursor is.
- **`publish` in two halves touches every commit.** W3 changes the single node's path with no replica yet, so that a
  fault or a slowdown there is found alone. Slice 6 found its slowdown only once data was flushed, so item 8 is
  measured with flushed data too.
- **A forced record that is damaged later looks like a torn write.** Recovery drops the end of the last segment from the
  first bad record (slice 1). On a replica that means forgetting what it acknowledged, which is finding 4 in small. Raft
  assumes a disk keeps what it forced. Telling the two apart needs the forced position kept somewhere else, and is
  left open.
- **Three replicas do three times the work:** every one flushes, merges and builds vector indexes.
- **A long pause looks like a death.** A stopped process may lead no longer when it wakes. The lease makes that
  safe, but on a loaded machine elections could come too often. The 1 to 2 s was a guess; W7's failovers gave no reason
  to change it (§13).
- **Two replicas are worse than one:** a majority of two is both, so either failing stops writes. The tool says so when
  asked to form two.
- **Between a lost disk and the next planned stop there is no spare.** Of three, two are left, and losing one more stops
  writes. The log says so at every start and once an hour.
- **Mixed versions.** Replacing a build one replica at a time needs replicas of two builds to understand each other. The
  messages declare their compatibility as the wire does, but nothing here tests a rolling upgrade across a format
  change.

---

## 12. After this slice

**M9** spreads the data: placement units and their directory, several shards, the gateway, ownership handoff,
cross-shard commits and leading closed timestamps. It builds on this slice's lease, which is the handoff rule applied
to a whole shard, and on its copies, which M9 filters to some units.

---

## 13. As built

**W0 (2026-12-22).** `Failover.lean` proves §6.1's four theorems and both counterexamples, with a run of one failover
that keeps the rules. `lake build` succeeds with no `sorry`, and `AxiomCheck` finds only the three standard axioms. The
model relaxed one rule, that the lease bounds commit stamps (N-4), and fixed what §6.1 lists for the code. The rulings
are in architecture.md.

**W1 (2026-12-22).** The files a replica needs, on the single node, which uses their new parts only at index and term.

- **Log format 2.** A record's payload begins with its index and term, and a segment's header says the index it begins
  at. **Replacing records begins a segment,** so what an older segment lost can be told from the headers after it. That
  matters to a feed, which reads one segment at a time. A leader's `LEASE` record is read and kept, and nothing writes
  one before W3.
- **Format 1** is numbered back from the first segment that says its index, or from 1, so a record keeps its index as
  older segments go.
- **Manifest format 3:** the coverage's index and term, the highest lease in what it covers, and `Replicas`. A store
  that is one of several is refused until W4.
- **`Vote`,** the file `VOTE`. A damaged one is an error, never "no vote".
- **`VersionStore.apply`** checks that records are applied in the order appended. `applyUpTo`, and holding back what is
  not known committed, wait for W4.
- **Expired keys** go beside other work only: each force deletes up to 16, and two more for each key it decides, so what
  has expired shrinks under any load, and an idle shard writes nothing. The deletions take no tick of the clock, so the
  sequencer still does what the model does. After 10 minutes of a steady stream each key costs a second small write.
- **Shown by:**
  - `LogReplacedTest`, with a crash at every write of 60 random histories;
  - `ReplicaFilesTest`;
  - `SequencerTest`'s two on expired keys;
  - `OldStoreTest`: a store written by the build before this one, kept in the repository, opens with every row and
    vector, loads its index files, and goes on.
  - Three planted faults in replacing were each caught, and `DifferentialTest` was run by hand and agrees.

**W2 (2026-12-22).** `knowledge-raft`, on its own: nothing in the engine uses it yet.

- **`Raft.step(now, input)`** answers an `Output` whose parts are to be done in order: force the vote, send the
  messages, append the records, apply what is committed. Appending and forcing may run beside other steps. The host then
  says which writes are on disk, by their numbers, so that a force which ends after its records were replaced counts for
  nothing.
- **The log stays with the host.** The core keeps the terms of its records and those not yet forced, and asks for others
  when a follower lacks them.
- **A replica calls a record committed only once it is on its own disk too.** Otherwise a crash could leave a store
  ahead of its log. This is a little stricter than N-6: **a leader whose own disk is the slowest waits for it,** though
  two followers have the record. To be weighed when W10 measures.
- **A new leader must propose a record at once,** which its lease will be (W3).
- **Copies:** the core says which followers need one, and `wantsCopy` whether one is safe to put in place. Making and
  sending it is W4's.
- **`LogWriter.replaceFrom` takes the term** the log goes on in. It may be below that of the records replaced, which W1
  had refused.
- **Shown by:**
  - `RaftTest`: 22 cases by name, among them figures 7 and 8 of the paper;
  - `RaftClusterTest`: 2,000 clusters of one, three and five, in about 10 s, with real log and vote files on disks that
    fail at any write, on `SimulatedNetwork`. 12,000 were run once: 6.8 million commits, 176,000 crashes, no fault
    found;
  - four planted faults are seen in every build: a vote sent before it is forced, a record called forced too early, a
    wiped replica voting, any log being good enough. A lease ignored, and a leader that decides early, are W4's;
  - eight rules of the core were broken by hand, one at a time. Seven were caught, by one of the two tests or both. The
    eighth, ignoring late refusals, only saves sending records again;
  - guard 1 (§9), red on a planted class.
- **How long an election takes** (simulated, 1 to 2 s, clocks up to 20 % off): once the faults end, a leader is followed
  after 0.4 s in the median, 2.4 s in 99 of 100, 3.2 s at most.

**W3 (2026-12-22).** The shard in two parts, on one replica, which commits through the core.

- **`Replica`** hosts the core for the only replica. It elects itself as it opens, with a vote on disk and a term of its
  own, and what it has forced is committed. It sends nothing until W4.
- **`Shard.lead` and `follow`** make and drop a `Leader`: the sequencer, the generator, the index builder and priority
  transactions. Without one, what needs it fails as **`NotLeader`,** a new exception, which says whether a commit is in
  doubt: one still queued is not, one already sent is. Only tests call `follow` before W4.
- **`send` and `settle`** are the halves of `publish`. Up to 8 batches are out (`knowledge.replica.batches`). Every
  answer waits for the batches sent before it, refusals too, since a refusal says that something else was committed.
- **The lease** is the first record of a batch (`knowledge.replica.lease`, 3 s). A read past half of it asks for a
  renewal and is served; one above it waits. The watermark given to clients and feeds stops at it. As W0 found, a
  commit's stamp need not be below it, so §6.4's "or stamp" does not hold.
- **An idle shard writes nothing.** The first read after more than a lease of idling waits for one commit.
- **A restart waits for the lower of the lease and `max_offset`.** Every read before it was this replica's own, on this
  clock. One down for longer than a lease does not wait at all. A store from before leases waits `max_offset`, as
  before.
- **The generator's reservation** rides in the leader's first batch, rather than being forced on its own.
- **Item 8.** Eight alternating rounds against the build before the slice, by their medians:

  | | Before | After | Cost |
  |---|---|---|---|
  | A lone commit, all in memory | 1.89 ms | 1.89 ms | 1.00 |
  | A lone commit, flushed data | 1.85 ms | 1.89 ms | 1.02 |
  | 10,000 micro-commits, all in memory | 66,400/s | 67,000/s | 0.99 |
  | 10,000 micro-commits, flushed data | 69,100/s | 68,200/s | 1.01 |

- **Shown by:**
  - `BatchesOutTest`, with a replica that commits only when told: 400 random histories come to the same outcomes and
    rows whether batches are committed at once or late;
  - `LeadTest`: the lease, leading again after following, a build finished by the next leader, and 300 random histories
    with crashes, in which the log always holds a lease for every read served;
  - `DifferentialTest`, which `mvn verify` skips, was run by hand and agrees with the model.
  - Eight faults were planted, one at a time. Five were caught. The other three showed gaps, a lease used before it
    was committed, writes on their way forgotten too early and an idle shard renewing its lease, and are caught by
    tests since added or mended.
- **Left to W4:** what several replicas need. Sending and hearing messages, waiting `max_offset` past another replica's
  lease, holding back records not known to be committed, copies, and what the audit has queued when the lead is lost.
  **Left to W5:** logging the waits a lease causes.

**W4 (2026-12-23).** Whole shards as replicas of each other, in simulation. No deployable runs more than one yet.

- **`Shard.openReplica`** opens one of several: it follows until elected. `replicate(heard)` is its replicator's step,
  and `replicateAt()` says when the next is due. `Peers` is the way to the others, and `PeerMessage` what they say.
  W5's daemon and links fill those in.
- **Held back:** a replica that opens applies only what its segments cover. The rest of its log waits until the core says
  it is committed, or is replaced.
- **Taking over:** the first record a new leader proposes is a lease that reaches no further than those before it. Once
  that is committed and applied, so is all it inherited. It then waits until its clock is `max_offset` past the
  highest lease in the log, and past the newest commit. Only then does the shard lead.
- **A lead is a `Lead`,** one for each term, which is what the sequencer writes through. When the term is over it takes no
  more records. A batch it refuses never left the replica, so it is not in doubt; one sent before is.
- **Copies are pulled:** the leader offers its segments, and the follower asks for one piece at a time, so a lost message
  costs one piece. Each file's checksums are checked before it counts. One replacement of the manifest puts them all in
  place, and the shard is then closed and opened again.
- **How much log is kept** for a follower that is down: `knowledge.replica.keep`, 1 GiB. This and the election's times
  are in `ReplicaSettings`; W5 gives them their names in the settings.
- **A restart keeps what the kept log is for.** Recovery reads the log only from the last flush on, so the terms before
  that come from the first record of each older segment. Without this, a leader that restarted would have sent a whole
  copy to any follower further behind than its last flush.
- **What a replica follows from its commits** (feeds, coverage of embeddings, vector indexes) goes no further than the
  lease, or the newest commit applied. The next leader may commit just above the lease, though the old one's clock had
  passed that.
- **Shown by:**
  - `ClusterTest`: 150 clusters of three and five in every build, about 3 s. Disks fail at any write, links lose, delay,
    repeat and part, whole replicas pause, and a replicator hangs while its replica goes on serving. 8,000 were run
    once: 507,000 commits acknowledged, 30,000 times a replica led, 84,000 crashes and 5,600 copies, no fault found. Its
    clients use snapshot isolation, the strongest there is so far;
  - `ReplicaThreadsTest`: three replicas in real time, a thread for each step, the leader cut off six times;
  - `HeldBackTest`: records held back and replaced, copies with a crash at every write and with damaged bytes, and the
    terms found again over 300 random logs;
  - guard 2 (§9), red on a planted class;
  - `DifferentialTest`, which `mvn verify` skips, was run by hand and agrees with the model.
- **The simulation found one fault in the build:** a segment's trailer names the segment by its number, and each replica
  numbers its own, so no copy could be put in place. The receiver now checks the trailer and writes its own number.
- **Planted faults.** Three are seen in every build: a lease ignored, a wait for it without `max_offset`, and a leader
  deciding early. The others were planted by hand, one at a time:
  - applying what is not committed, and a force left out, were seen at once;
  - a commit in doubt called refused, the wait without `max_offset`, and followers of commits going past the lease were
    not, until `ClusterTest` was made sharper;
  - a vote not saved is seen only after many clusters (66 and 335 in two runs); `RaftClusterTest` is the test for that;
  - a copy that loses the lease is caught by `HeldBackTest`;
  - **one is not caught:** a copy put in place without asking again whether it is still wanted. That can matter only
    within one step, and the check stays.
- **Speed is as in W3.** Twelve alternating rounds against the build before the slice, by their medians: a lone commit
  1.84 → 1.80 ms in memory and 1.45 → 1.41 ms flushed, streams within 2 %. A lone commit takes about 1.1 or 1.9 ms from
  one run to the next in either build, so fewer rounds can mislead.
- **`EmbedWorkTest`** had asserted at once what a tracker does a moment after a commit. It now waits for it.
- **Not yet shown:** changefeeds and vector indexes on a follower are kept up by the same path as on a leader, but no test
  with faults reads them there. That belongs with followers' reads (W9).
- **Left to W5:** the daemon, the links, and the log's lines. What the audit has queued when the lead is lost stays
  queued until this replica leads again.

### W5: three replicas on daemons (done 2026-12-23)

- **A cluster runs.** The tool forms a directory, each copy of it is given its number, and three servers started on them
  link, elect a leader and serve. [building.md](../building.md) says how. Clients still have to be sent to the leader by
  whoever configures them: a port that only the leader opens is W7.
- **`Replicator`** is one more daemon of the shard's runtime. It steps the replica, sends what the step says and hands it
  what arrives. A single node has it too, and it does nothing there.
- **Links between replicas** have an end of their own (`accept.peers.address`), and each replica connects to those with
  a lower number (`connect.below.addresses`, the runtime's G1). Both sides prove `knowledge.replica.key.file` before
  anything else is heard, by an HMAC over the forming, both numbers and both nonces. A client is refused at that end, and
  nothing a replica says is heard at the clients'.
- **A follower serves no client yet:** a login there is refused, and says so. Followers' sessions are W9.
- **The first admin** is made by whichever replica leads. `knowledge.auth.init.file` may be given to all of them, and
  with `knowledge.auth.init.consume` each deletes its own once it knows of an admin.
- **After a copy of the store** the replica's process ends with status 70 and is started again by its server, as after
  any failure of the shard. `WhenReplaced` lets a test do otherwise.
- **`Engine.replicas()`** lists them to an `ADMIN`: which leads, how far each is behind, how long it has been silent.
- **The tool** (`--replicas=show`, `form`, `adopt`) is the server's own program. `form` wants to see a majority of the old
  replicas and none further along than the one it forms from, or `--accept-loss`. It refuses a directory in use.
- **Settings named here,** with W4's values: `knowledge.replica.keep` (1 GiB), `.heartbeat` (100 ms), `.election` (1 s) and
  `.slow` (100 ms).
- **The log** has every line of §6.8 but the sessions', which waits for W6. A failover is a warning, not information, or
  a console in the default mode would not show it.
- **Shown by:**
  - the engine's suites on three replicas (`suites-on-three-replicas`), beside the other ways they run. Two cases that
    open the store alone are skipped there;
  - `FormTest`: item 7, and a new database formed from nothing, listening on TCP with its first admin;
  - `LoggedTest` and `ReplicaLogTest`: item 13;
  - `PeerKeyTest`: what a proof is good for, and which stores may not start;
  - guard 3 (§9), red on a planted class;
  - `DifferentialTest`, run by hand, since the sequencer was touched.
- **Planted faults,** by hand: any proof accepted, messages heard over a link that proved nothing, and the handshake
  begun at the clients' end. Each turns `LoggedTest` red. The last did not at first, and the test was made sharper.
- **Real processes, by hand only:** three servers on loopback were formed, started, and the leader's shard killed.
  Another led 1.3 s after the leader was last heard, and the killed one came back as a follower. No test does this
  before W7.
- **That run found what no test had.** A replica that listened on TCP did not start at all: it looked for an admin's
  password, which only a leader can read. Then one given an init file ended as soon as it looked again. The suites had
  missed both, as they listen in-VM. `FormTest` now listens on TCP.
- **Also found:** a commit submitted while a shard shuts down was never answered, and its caller waited 30 s. Closing now
  refuses what is queued at once (`LeadTest`).
- **A valid micro-commit could be refused,** since W3 or W4, on a single node too. While a batch was being applied, the
  watermark that coverage and feeds go by was for a moment above what may be read, and a commit validated at it was told
  so. Nothing wrong was read or written. `EmbedRaceTest` met it once, in a full build; `LeadTest` now does every time.
- **Micro-commits could be refused after a link came back,** since slice 5. The runtime holds what is sent once a link
  has failed, and the client, hearing of it a little later, sends the same again. The server counted both copies as in
  flight, so a client using all it may (1,000) was refused some. A copy of one in flight now takes no room and gets its
  answer (`ResentStreamTest`). `LostStreamTest` met it once, in a full build.
- **To know when tuning `keep`:** the five minutes a changefeed may be behind (`knowledge.feed.window`) hold the log as
  well. A follower needs a copy only once it is past both.
- **Not explained:** one suite, `CoveringTest`, took 35 s in one early run and never again. Another build was running on
  the machine at the time, which is the likely cause but was not shown to be.
- **For `vexelray-runtime` (G6, proposed):** a server restarts its shard three times in its life, and the count never goes
  back. Every copy of the store uses one, so a server that runs for months can run out. With `--spawn.shard.in=same`
  there is no child to restart, and a copy ends the server. A count that refills after a while of running well would do.

### W6: sessions that outlive a link (done 2026-12-23)

- **A dropped link is a pause.** Transactions, priority ones too, their claims, cursors, queries, streams and schema
  changes go on once the client is back within 30 s (`knowledge.session.resume`; `0s` ends a session with its link, as
  before). It serves a single node as well as a cluster.
- **How.** `Hello` names the session, or asks for a name; `Welcome` gives the name and says whether the session goes on.
  The client sends again every request it has no answer to, in order and under its number, before anything new. The
  server runs each number once (`Replies`), and keeps each reply until `Received` says that it came. `Leave` ends a
  session at once.
- **What waits at the client's end while the link is down** reaches the server before the login. It is left out there,
  and sent again by the client, or it would be done before what the drop had lost.
- **The name is 16 random bytes,** of use only to someone who logs in as the same role. It crosses in clear until links
  are encrypted (G3).
- **Bounds, provisional:** 16,384 replies or 128 MiB kept for one session. The client says what it has had every 64
  replies or 64 KiB, so only one that never does meets them. Its session then ends with its link.
- **A session that is gone** (a restart, another leader, 30 s away) is what a lost link used to be: `SessionLost` for what
  was open, a commit's answer settled by its key, a micro-commit sent again. A `begin` caught by it is simply asked
  again. A schema or security change that had been sent fails as `OutcomeUnknown`.
- **`Engine.run`** is in `Attempts`, for every engine. It waits 2 ms, then twice as long each time up to half a second,
  for 60 s unless told otherwise. `Engine.settle(key)` is public as well: what became of a commit, or that it is not
  applied and never will be.
- **A silent link and an ordinary transaction.** Noticing takes 30 s, and a write must commit within 30 s of its
  snapshot (δ). So such a transaction is kept, but is too late to commit; `run` begins it again. Priority transactions
  and reads go on.
- **The log** warns when links drop three times in a minute, says how long they had been idle, and names an idle limit
  in between if that is always about the same. It also says when a session ended for want of its client, and what was
  open in it.
- **Shown by:**
  - `ResumeTest`: item 12, with 80 cuts spread over every byte of a transaction, each way, for ordinary and priority ones;
    a client gone for too long; one that closes; a link that dies silently (given up after 30.3 s);
  - `SessionTest`: the protocol, message by message; `RepliesTest` and `LinkLogTest`;
  - `RunTest`: four threads counting up one row through conflicts, 20 lost sessions and five restarts of the server, and
    ending at the number of runs that returned; `AttemptsTest`: each way that a commit can end;
  - `LostStreamTest`, both ways; `LostLinkTest`, `PriorityLinkTest` and `CoverageLinkTest` with `0s`, for lost sessions.
- **Planted faults:** a request done again, any role given the session, early requests kept, a session that never ends,
  `Leave` ignored, nothing sent again, and a commit in doubt run again. Each turns a test red. Sending again in the
  wrong order does not: only inserts are sent without waiting for the one before, and their order means nothing.
- **An older fault, found by `SessionTest`:** a role changed at the moment the first admin was being made
  (`knowledge.auth.init.file`) could end the server with status 70. The admin is now tried again.
- **A test corrected:** `FormTest` took one copy of the store to be always enough. With its log of 32 KiB the leader can
  drop more before the first is in use, and sends another.
- **Until W7,** a client whose server becomes a follower is refused at its next login, and does not look for the leader.

### W7: finding the leader, handing over, real processes (done 2026-12-23)

- **Only the leader's port is open.** `clients` is declared closed, and a daemon of its own, `ClientPort`, opens it when
  the replica begins to lead and closes it when it ceases to. A single node opens it as it starts. Closing it writes
  what was answered, then ends the sessions, so a commit on its way is told that it is in doubt before the link goes.
- **A client is given every address,** split on commas. The runtime's connect end tries them in turn. Between two rounds
  it waits at most 250 ms here (`connect.server.backoff`), not its own 5 s.
- **A client that comes just as the port closes** is refused as `not leader`, not as a failed login, which would be for
  good. It goes on looking.
- **A call that has waited 5 s for a server** is logged by the client (`knowledge.client`), with where it looked, and
  again every 30 s; and so is the login that ends it.
- **`Replicas.handOver(to)`** needs `ADMIN`. With 0 it takes the replica furthest along. It is refused, with nothing
  changed, if that one is silent for longer than the shortest election time, needs a copy, or is not there. Its record
  in `$audit` (`lead handed over`) is committed first. The old leader then decides nothing more. If the new one has not
  taken the lead within the longest election time, the old one leads again, in the same term.
- **Handing over costs the lease,** for the author to confirm: up to 3 s and `max_offset`, as after a crash, less the
  time to notice and elect. A last, shorter lease would save it, and needs the proof extended first. Nor does a server
  that is told to stop hand over by itself.
- **Measured** by `FailoverTest`, with the defaults, three servers and their shards as six processes on one machine:

  | The leader is | Writes accepted again after | And |
  |---|---|---|
  | Killed, ten times | 2.5 to 4.1 s | About 17,000 commits and micro-commits acknowledged, all there, each once |
  | Cut off, writes on their way | 2.8 to 4.0 s | It acknowledged nothing later than 1 ms after the cut. Its port closed after 2.1 to 2.4 s |
  | Cut off, nothing on its way | 2.9 to 3.8 s | It answered reads for 2.0 s, until its lease ended |
  | Suspended for some seconds | 2.4 s | When it went on, its port closed and its clients were at the new leader within 0.7 s |

- **The election time stays 1 to 2 s.** Noticing and electing happen while the old lease runs out, so a shorter one
  would gain little. The lease is what a failover waits for.
- **Reads at a cut-off leader usually stop at once,** not at the end of its lease: one waits for the commits on their way
  below its snapshot, and these no longer end.
- **A leader that stands still and never goes on** keeps its clients until they notice that the link is silent, 30 s (G4).
  New clients find the new leader at once. A shorter limit is the runtime's to give.
- **Shown by:**
  - `FailoverTest`: items 4 and 5. Each reader at the old leader checks that it reads no less than was acknowledged
    anywhere before it asked;
  - `HandOverTest`: the lead handed round with a client going along, each refusal, the client's log line, and a login at
    one that has ceased to lead;
  - `ClusterTest`, which now hands over at random, a third of the time to one that is cut off then: 3,000 clusters, 3,510
    times told to, of which 171 led on;
  - `FormTest`: a follower's port refuses, and a client with all three addresses finds the leader.
- **A test corrected:** since W6 `QueryLaneTest` waited 30 s for a session that is kept for 30 s, and failed about half the
  time. It now has its sessions end with their link.
- **Planted faults,** each turning a test red: the lease not waited out, the port open always, `not leader` taken for a
  failed login, a silent replica handed to, and leading again while still handing over.

### W8: a proxy in front (done 2026-12-23, but for nginx)

- **Nothing in the engine had to change for it.** A client is given the proxy's address alone. The proxy finds the leader
  by which port accepts, by checking the ports or by trying them.
- **A fault found:** a proxy that kept closing one session's idle links was reported as trouble in the network. The
  server counted a link's idle time from the session's last request, on whichever link that was. It now counts from when
  the link began, and the line names the idle limit as the cause, as §6.8 asks.
- **The client's line for a call that waits** no longer says that nobody accepts a connection, since a proxy does accept
  it. It says that nobody has answered, and what a proxy looks for.
- **The tests' proxy** (`Proxy`) works in both ways that real ones do: it checks each port every 500 ms, as HAProxy does,
  or tries each in turn, as nginx does. It drops, stalls and closes idle links.
- **Measured,** with every client behind one address, and the defaults, on one machine:

  | Ten kills of the leader behind | Writes accepted again after |
  |---|---|
  | The tests' proxy, checking and trying by turns | 2.6 to 4.0 s |
  | HAProxy 3.4.11, with `docs/proxy/haproxy.cfg` | 2.8 to 4.5 s |

  Nothing acknowledged was lost in either, and nothing was done twice.
- **HAProxy,** also by hand (`RealProxyTest`, which `mvn verify` skips): a link idle for 75 s, past its limit of a minute,
  stays open. It was built from its source with MSYS2, since it has no Windows build.
- **A leader whose process is suspended** still has connections accepted by its system. Behind HAProxy a new client wrote
  after 5.4 s, once it had given up the first connection, and one that was there after 27 s.
- **Left to do: nginx.** Its configuration is in `docs/proxy/nginx.conf`, marked as not tried. With its program at hand:
  `-Dtest=RealProxyTest -Dknowledge.proxy=nginx -Dknowledge.proxy.program=<path>`.
- **Shown by `ProxyTest`:** the kills; links dropped at random 60 times through a kill and a handover, then all links gone
  silent, which was noticed after 30 s; and idle links closed after 6 s, but none by a proxy that allows 12 s.
- **Planted faults,** each turning it red: the port open always, and the idle time not begun anew.
- Item 6's part of item 11 is W9's.
