# Slice 5: the server and its client

Status: **done** 2026-12-17: drafted 2026-12-06, its decisions ruled as recommended by the author the same day (§4).
W0 to W7 are done (§10), and §1 holds; C-16's bounds were set by the author on 2026-12-17. This is the first half of M7 in [architecture.md](../architecture.md) §15 (C-1 below):
an application talks to the engine over a link, in its own JVM or across a network. What is built, the decisions it
needs, the order to build it in, and how each step is shown to be done.

After slice R, code that uses the `Engine` runs inside the shard-replica runtime, as a `@Local` value (slice R, R-2).
Nothing outside that runtime can reach the engine. This slice adds the following:

- A **session** on the server.
- A **wire protocol** of intrabuf records.
- A **client** that implements the same `Engine` and `Txn` interfaces over that protocol. An application cannot tell
  it from the engine in process, except by latency and by what a lost link can do.
- **`knowledge-embedded`**: the same client, linked to a server in the application's own JVM over the in-VM transport.
- The two streams of architecture.md §7.2:
  - **changefeeds**, committed changes in timestamp order with watermarks;
  - **streamed micro-commits**, pipelined independent commits, each with an idempotency key.

**The commit protocol does not change.** A remote commit enters the sequencer the way a local one does, and a
resend is answered from the idempotency key, which the proofs already cover (`resubmit`). The changefeed and
read-your-writes are new promises made to clients. They are proved before they are built (§1 item 7, W0).

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards with this slice's rules (§9),
   each shown red on a planted violation.
2. **The same answers over the wire.** The suites that slice R runs on daemons run a third time with each engine
   they open being a client linked to a server:
   - the engine, entity, index, query, graph, anomaly, integrity and vector suites;
   - over the in-VM transport, and one representative suite over loopback TCP;
   - the history checkers find no anomaly.
3. **Embedded.** An application calls `KnowledgeEmbedded.start(settings)` and gets an `Engine`, with the server and
   shard-replica runtimes in its own JVM. The acceptance workload passes through it. Closing the engine closes the
   runtimes in order.
4. **Lost links lose nothing.** The test cuts the link of a client streaming micro-commits, at random points, ten
   times. The client reconnects and resends what had no outcome. Every commit is applied exactly once: a resent one
   is answered with its original outcome. Every acknowledged commit is there, and nothing unacknowledged is
   half-there. The server releases each cut session's open transactions.
5. **The changefeed is exact.** A feed subscribed from timestamp *T* gives every change committed after *T*, once
   each, in commit-timestamp order, a commit's changes together. It holds for any table filter, through the server's
   restart within the feed window, and through a feed dropped for falling behind and resumed. Each watermark *W* it
   sends means no change at or below *W* is still to come, and watermarks only rise. A feed checker holds all of this
   against the log.
6. **Latency is measured and bounded.** The numbers are recorded here, as slice R did for its frame (C-16):
   - a lone synchronous commit and a point read, through the client over in-VM and over loopback TCP, against the
     engine in its own runtime;
   - a stream of 10,000 micro-commits from one session, against the same commits from 16 threads in process.
7. **Proved first.** The Lean model gains a changefeed reading the log and a session's read-your-writes rule, with
   proofs that a watermark is final and that a session never reads below its own last commit. No `sorry`.
   `DifferentialTest` checks the Java feed against the model's.
8. **Native.** `mvn -Pnative verify` builds the server binary and a client acceptance binary, with empty reachability
   config. The client binary's workload passes against the server binary over UDS and TCP. Slice R's kill test passes
   with the writer in the client process, killed instead of the shard.

---

## 2. Scope

**In:**

- **`knowledge-wire`:** the protocol's intrabuf records and their topics. Rows travel as row-codec bytes, the plan
  IR in its own codec, IDs as 12 bytes, and definitions as records.
- **Sessions on the server:**
  - a `Sessions` daemon in the shard-replica runtime, one session per client link, holding its open transactions;
  - a query job lane for reads that run long.
- **`knowledge-client`:**
  - a client runtime the application launches in its JVM;
  - `Engine` and `Txn` over it, with commit futures, read-your-writes and reconnection;
  - a `Changefeed` and a `CommitStream`.
- **`knowledge-embedded`:** a server and its client in one JVM, over the in-VM transport.
- **A server that accepts clients:** it listens on `knowledge.listen` (UDS or TCP), once the runtime can accept a link
  it did not spawn (G1).
- **Registration as data.** `Engine.register(Schema)` sends the schema's definitions. The codecs stay with the
  client, and the server registers from the definitions alone (§6.4).
- **ID blocks** (§17 Q18): a session leases IDs in blocks, so a client allocates them without a round trip per
  insert.
- **Changefeeds** read from the log, kept for a feed window, and live from the sequencer's applied records.
- **Streamed micro-commits:** a whole write set per message, pipelined, outcomes streamed back.
- **The proofs** of §1 item 7.

**Out, and where it goes:**

| Not in slice 5 | Where |
|---|---|
| Priority transactions: pessimistic write intents, the lock budget (architecture.md §7.3) | Slice 6 (M7's second half, C-1). A commit protocol change, proved first, and it needs M6's `COMMIT_PRIORITY` |
| Asynchronous embedding versions: embedders, conditional stale-refusing writes, the coverage watermark (§5.5, Q15, Q16) | Slice 6. The conditional write is a sequencer change; the embedder rides this slice's changefeed and micro-commits |
| Authentication, privileges, row-level security | M6. Sessions are where it attaches. Until then every session is untrusted, without `TRUSTED_CLOCK` or `COMMIT_PRIORITY` (C-12) |
| The gateway runtime: routing, scatter-gather | M9, when there is more than one shard to route to (C-2) |
| Postgres wire protocol, JDBC (§17 Q4) | Later, if at all |
| Client-side caching of reads, or a working copy kept from the feed | The application's, on top of the changefeed |
| Several shards behind one client | M9 |

---

## 3. Rules that hold for the whole slice

The earlier slices' rules hold unchanged: libraries own no threads, there is no reflection or runtime discovery, the
outside is behind interfaces, every file format is versioned and checksummed, and only the daemon and deployable
modules know the runtime. In addition:

- **The client is the engine's interface, not a second one.** `knowledge-client` implements `Engine` and `Txn` from
  `knowledge-api`. A behaviour that cannot be the same over a link is documented on the interface, not added beside
  it. The cases are a lost link, and the commits whose outcome it leaves unknown.
- **What crosses a link is an intrabuf record** in `knowledge-wire`, with a declared compatibility mode, `BACKWARD` at
  least (architecture.md §13). Rows, IR and IDs travel in the engine's own versioned codecs, carried as bytes in
  those records, so a schema of the wire and a format of the store never drift apart.
- **Every ask has a deadline** (the runtime's §2.5). A request carries one, and a missed deadline is an
  `EngineException` naming it, never a hang.
- **The server trusts nothing from a client.** Rows are checked against the catalog, IR is analysed against it, and a
  stamp or snapshot from an untrusted session is refused, as the engine in process already does.
- **No engine module names elektro-Q.** Links remain the runtime's, as in slice R.

---

## 4. Decisions for this slice

**Ruled as recommended** (the author, 2026-12-06): each row's right-hand column is now the decision. Those that change
architecture.md are carried into it: C-1 into §15, C-2 into §11.0 and §15, C-11 into §17 Q18, and C-12 into §17 Q8.
C-16's bounds were set by the author on 2026-12-17, at twice the measured numbers (its row).

| | Question | Decision |
|---|---|---|
| **C-1** | M7 holds the wire and client, both streams, priority transactions and asynchronous embedding versions: five pieces, two of them changes to the commit protocol. | **Split M7 in two.** This slice is the wire, sessions, client, embedded mode, changefeeds and micro-commits, with no change to the commit protocol. **Slice 6** holds priority transactions and asynchronous embedding versions, the two sequencer changes. Each is proved first, and both need privileges, so slice 6 comes with or after M6. |
| **C-2** | Where sessions live. Slice R's §2 put the gateway runtime in M7. | **In the shard-replica runtime, as a `Sessions` daemon**, because the `Engine` is `@Local` there (R-2). A gateway runtime in front of one shard would only forward each request across one more link. The gateway arrives with something to route, in M9, and auth (M6) attaches to the session wherever it lives. architecture.md §11.0 and §15 move the gateway to M9. *Rejected:* a gateway now, which doubles every round trip for no routing. |
| **C-3** | What the client is. An application need not be a VexelRay runtime, but a link is the runtime's, and libraries own no threads. | **A small client runtime in `knowledge-client`**, `@VexelRuntime(name = "client")`, which `KnowledgeClient.connect(address)` launches headless in the application's JVM. Its one daemon holds the link. The `Engine` it answers is hand-written code that sends requests through the runtime and completes futures from the replies. The threads are the runtime's, and the link is the runtime's. *Rejected:* a socket library of the engine's own, which would put a wire format and I/O threads in engine code outside the runtime. |
| **C-4** | How a client reaches a server it did not spawn. Today the runtime's links are only between parent and child. | **The runtime gains accepted links (G1).** A runtime listens at an address, peers connect to it, and each connection is a link with its own key and state. It is fixed in the runtime, as ruled for slice R's gaps, and R6b's cluster needs the same. Embedded mode uses the same code over in-VM. |
| **C-5** | Where an interactive transaction's state lives. | **On the server, in its session.** Each `Txn` call is an ask with a deadline, writes are buffered server-side as they are today, and the commit is one more ask. *Rejected:* buffering writes in the client. Queries, scans and checks read the transaction's own writes, and moving that overlay into the client would duplicate the read path. Streamed micro-commits (C-10) are the path without round trips. |
| **C-6** | What a lost link does. | The server **abandons the session's open transactions** once the link is down, and the client **reconnects** with a new session. A commit whose outcome did not arrive is **resent with its idempotency key**: the client gives every commit a key, generated if the caller gave none. Its future then resolves with the original outcome, so `Duplicate` never reaches the caller for a resend it did not make. A `Txn` still open on the old session fails with `EngineException("link lost")`. A resend after the idempotency window (10 min) is refused as unknown, not retried. |
| **C-7** | Read-your-writes (architecture.md §8) on one node. | **The client tracks the highest commit timestamp it has seen**, from outcomes and feeds, and sends it with each `begin`. The server's snapshot is at or above it, waiting for the applied watermark to reach it. On one node this already holds, but it is made explicit, and tested with async commits, so M8's copies keep it. |
| **C-8** | Where a changefeed reads from. The log is deleted once flushed (slice 1, S4). | **The log, kept for a feed window.** A log segment is deleted once it is flushed *and* older than `knowledge.feed.window` (default R, 5 min). A feed from *T* inside the window replays the log from the first commit above *T*, then goes live from the sequencer's applied records, with no gap and no repeat at the seam. A *T* outside the window is refused (`feed too old`). With `withSnapshot`, a feed first gives the rows at *T*, then the changes after it. Watermarks are the applied watermark, sent after each batch and at least every `knowledge.feed.every` (100 ms). The log is already in timestamp order (`log_ordered`). *Rejected:* diffing MVCC versions. That gives no single order, and it loses deletes. |
| **C-9** | A feed whose consumer is slow. | **Bounded and dropped, never blocking.** Each feed has a bounded outbox (`knowledge.feed.buffer`, 10,000 changes). A feed that overflows it is ended with `FeedLost(lastWatermark)`, and the client resubscribes from that watermark inside the window. The sequencer never waits for a consumer. |
| **C-10** | What a streamed micro-commit carries. | **A whole write set in one message:** the rows written and deleted, a snapshot (normally the watermark of the client's working copy, from its feed), and an idempotency key. It is validated and ranked like any commit at that snapshot, with the deadline X applying. Outcomes stream back keyed by idempotency key, in completion order. The client does not wait between sends. Reads are not part of it: an application that needs reads in the commit uses a `Txn`. |
| **C-11** | IDs for a client's inserts (§17 Q18: *"Later, gateways lease blocks of IDs to their clients"*). | **A session leases blocks.** The client asks for `n` IDs of a classifier (default 256), and the shard's generator allocates them at once, as it allocates for one insert. The client refills when half a block is used. A block is consumed or abandoned, never returned, so an abandoned block is a gap like an abort's. This needs no generator per client and no change to the 16-bit generator field. `Txn.insert` and `newRef` take from the block, so an insert costs no round trip unless the block is empty. |
| **C-12** | Who may stream (§17 Q8), before M6 has privileges. | **Every session is untrusted until M6.** It may use changefeeds and micro-commits, but it gets server timestamps only: a stamp or a trusted snapshot is refused. A session has at most `knowledge.stream.inflight` (1,000) micro-commits without an outcome, and the next waits for one. M6 turns these into per-role limits. |
| **C-13** | How registration crosses a link. A `Schema` holds codecs, which are code. | **As data.** The client sends the schema's `TableDef`s, `GraphDef`s and `EmbeddingDef`s, and the server registers from them. `Shard.register` is split so its checks take definitions only, which they nearly do already. The codecs stay in the client, which encodes entities to rows and decodes them back. `Result<T>` is decoded client-side from the rows a query returns. |
| **C-14** | Large results: a scan or query may not fit one message. | **Pages.** A `RowCursor` and a query result arrive in pages of `knowledge.client.page` rows (1,000), each fetched by an ask as the cursor reaches it, at the transaction's snapshot. Closing the cursor releases the server's state. A query's `maxRows` bound still applies on the server. |
| **C-15** | The wire's compatibility (architecture.md §13). | **`BACKWARD` for requests and `FULL` for replies and feed records**, names under `knowledge.wire.`. A client and server one build apart understand each other, and two further apart are refused at connect, by intrabuf's fingerprint, before anything is decoded. The rules for which builds must interoperate wait for the first release. |
| **C-16** | The latency bounds of §1 item 6. | **Measured before bounded**, as R-6's frame was. W2 measures over in-VM and W3 over loopback TCP. The bounds written into the tests are then the author's, from those numbers. A first guess, for scale: in-VM within 0.2 ms of in-process per ask, and a micro-commit stream at least as fast as 16 threads in process. **Ruled 2026-12-17, at twice the measured numbers:** through the client, each median within twice the worst measured (a point read 0.142 ms over in-VM and 0.154 ms over TCP; a lone commit 3.48 ms and 3.46 ms), and every round of a stream at least half the slowest measured (4,600 commits/s over in-VM, 5,200 over TCP). `ClientLatencyTest` and `StreamThroughputTest` assert them; each is a system property for a slower machine. |

---

## 5. What the runtime does not have yet

Found while drafting. **Raised as the runtime's Q23** (2026-12-06, its clean-slate.md §5.5), with a recommendation
that covers all four. **Ruled A and built in the runtime the same day**; what each became is in §10, "As built in W0".

| | Gap | For slice 5 |
|---|---|---|
| **G1** | **Accepted links.** A link exists only between a parent and the child it spawned. A server cannot accept a client it did not start, and R6b's cluster cannot join peers. | **Build it in the runtime:** a runtime listens at an address (`uds:` or `tcp:`), each peer that connects is a link with its own key and `LinkState`, and the peer's records cross as a spawned child's do. The client connects to an address instead of spawning. Q7's rule for what a link carries applies unchanged. |
| **G2** | **Replies to a caller outside parts.** The application's threads call `Txn.get` and wait. Those threads are not daemons, and the runtime's asks are made by parts. | Probably nothing to build. The client daemon sends on behalf of an outside caller and completes a `CompletableFuture` keyed by request id when the reply arrives. A `Sender` is already safe from any thread. Shown in W2. If it needs a runtime API (an "ask from outside" end), that goes to the runtime as G1 does. |
| **G3** | **A bounded outbox per peer.** A feed must not let one slow client fill the server's memory. `Outbox` bounds a spawn link. | Check that an accepted link gets the same bound, and that overflowing it is reported to the sender (C-9) rather than blocking it. |
| **G4** | **Message size.** A page of rows, or a large IR, may be larger than elektro-Q sends in one message. | Find the limit in W1. If it is below a page, either the runtime fragments, or pages are sized to fit. The runtime is the better place. |
| **G5** | **A runtime launched in the background, in process** (found in W2). `Headless` blocks its caller; `Runtimes`, which does not, is a test harness. | **Built in W6:** the runtime's `Background`, which `KnowledgeClient.connect` uses. Until then the caller launched the client runtime and handed it to `ClientEngine.over`. |
| **G6** | **The processor's peer check in a library** (found in W2). A daemon taking a `Peer`, compiled with no entry, is refused for want of an accept end. | A fault in Q23's own commit. **Fixed in W6**, in the runtime: `knowledge-shard-runtime` is compiled with its processor again. |
| **G7** | **A lane for a session's long reads** (found in W3). A `@Job` takes only messages, deeply immutable, and only a daemon may answer a `Peer`, so a query cannot be handed to a lane with the open transaction it reads in. | Queries and scans run on the `Sessions` daemon's thread, and a long one holds up the other sessions. Raised with the runtime after its refactor, with G5 and G6. **Fixed 2026-12-17**, ruled by the author: local job requests with a trusted handle. In the runtime, a daemon's payload on a `@Local` topic, which never crosses a link, is held to the lane rule (T2.4) instead of being an intrabuf record, and a library may vouch for its own handles (`Vouch`, on the processor path). The engine vouches for `Txn`, `Rel` and `QueryResult` (`knowledge-vouch`), and `Sessions` hands each query to `QueryJob` on the job pool, its transaction busy until the reply. |
| **G8** | **The address an accept end bound** (found in W3). Given `tcp:<host>:0`, the end listens at a port the system picks and logs it, but the runtime's parts cannot read it. | Tests choose a free port first. A server meant to be found is given its port. Raised with G7. **Fixed 2026-12-17**, in the runtime: an accept end publishes `Listening(end, address)`, a keyed state, once it binds, so its runtime's parts hear the port. The client tests give the server port 0 and connect where it says. |
| **G9** | **An overflow a daemon can hear** (found in W5). A record a peer's link cannot take is refused and reported as an `Overflow`, which is not an intrabuf record, so a daemon cannot subscribe to it. | Feeds number their records, and the client finds a refused one by the gap. Raised with G7. **Fixed 2026-12-17**, in the runtime: `Overflow` and `Peer` are intrabuf records, and `Overflow` is a keyed state, one per peer and topic, its count rising, so a daemon may hear it. `Feeds` now ends a client's feeds when one of their records is refused, freeing what they hold, and tells the client with `FeedLost`, again with backoff up to 10 s until the client unsubscribes, which it now does on hearing one. The gap in the numbers still tells the client too. |

---

## 6. Design, by component

### 6.1 The wire (`knowledge-wire`)

- **Requests**, from the client. Each has a request id and a deadline:
  - `Begin` (options, the read-your-writes floor);
  - `Get`, `Scan`, `ScanIndex`, `ScanUnder`, `Insert`, `Update`, `Delete`, `Embed`, `Unembed`, `Vector`;
  - `Query` (IR bytes), `Explain`, `NextPage`, `CloseCursor`;
  - `Commit` (options, async flag), `Abandon`;
  - `Ddl`, `Register` (definitions), `Definitions` (a table, graph or space by name);
  - `Ids` (classifier, count);
  - `Subscribe` (tables, from *T*, with or without a snapshot), `Unsubscribe`;
  - `Stream` (one micro-commit).
- **Replies.** Each carries the request id:
  - a value: rows, a page, an ID block, definitions, a plan;
  - an `Outcome`;
  - or a refusal, carrying the `EngineException`'s text and a kind (refused, unknown, too old, link lost).
- **Feed records:** `Change` (commit timestamp, table, ID, the row after or a delete) grouped in `CommitChanges`, then
  `Watermark` and `FeedLost`.
- **A session is the link.** No session id travels, because the link's key is the session's. A request arriving on
  a link with no session opens one.

### 6.2 Sessions (`knowledge-shard-runtime`)

- **A `Sessions` daemon** takes the `@Local Engine`, hears the requests of every client link keyed by link, and keeps
  each session's open `Txn`s, cursors, ID-block lease and feeds.
- **A `Txn` is touched by one thread at a time.** Requests for one session are handled in arrival order on the
  daemon's thread.
- **Nothing blocks the daemon:**
  - A commit uses `commitAsync`, and its outcome is sent when the future completes.
  - A read that must wait for the applied watermark waits on the query lane.
  - Queries and scans run on a `@Job` lane (`queries`), so a long query does not hold up other sessions.
- **A session ends** when its link is lost or closed. Its open transactions are abandoned, its cursors closed and its
  feeds ended. Its ID block is simply forgotten.
- **Feeds** are fed by a `Feeds` part listening to the sequencer's applied records (the hook `VectorIndexes` already
  uses), and by a log reader for the replay from *T* (C-8). The seam is taken at the applied watermark, under the
  sequencer's publish, so no commit is in both or neither.

### 6.3 The client (`knowledge-client`)

- **`KnowledgeClient.connect(address, settings)`** launches the client runtime and links it. It answers an `Engine`.
- **`ClientEngine` and `ClientTxn`** implement the interfaces. Each call is one ask. `Txn.insert` takes an ID from the
  session's block. `commitAsync` answers the future of the outcome.
- **Reconnection** (C-6): on `LinkState` down, the client reconnects with backoff, opens a new session, and resends
  every commit still without an outcome, with its key. Open transactions fail.
- **`Changefeed`** is an iterator of `CommitChanges` and `Watermark`. On `FeedLost` it resubscribes from its last
  watermark, so the caller only sees a gap if the window has passed.
- **`CommitStream`**: `send(writes)` answers a future. At most the in-flight limit are open at once.

### 6.4 Registration as data (`knowledge-txn`)

- `Shard.register` splits into reading a `Schema` into definitions, which stays in process, and registering those
  definitions, which is what the server runs. The compatibility checks already compare definitions.
- The client keeps the `Schema`'s codecs, encodes entities to rows, and decodes rows to entities.

### 6.5 The log kept for feeds (`knowledge-storage`)

- `VersionStore` deletes a flushed log segment only once its last commit is older than the feed window. The manifest
  records the first segment still kept. A log reader reads committed records from a position, or from the first
  commit above a timestamp, over whole segments.
- The disk this costs is the window's worth of log. It is reported by the shard, and `knowledge.feed.window = 0`
  keeps today's behaviour and refuses every feed from the past.

### 6.6 Embedded (`knowledge-embedded`)

- `KnowledgeEmbedded.start(settings)` launches the server runtime with `spawn.shard.in=same` and `knowledge.listen` at
  an in-VM address. It then connects a client to that address and answers the client's `Engine`.
- `close()` closes the client, then the server, which closes the shard.

### 6.7 The proofs (`proofs/`)

- **A feed in the model:** a function of the log and the applied watermark, giving the records above *T* in order,
  with each watermark at or below the applied one.
  - `feed_final`: no record at or below a sent watermark appears later.
  - `feed_complete`: every record in the log above *T* is given once.
  - `feed_seam`: replay then live gives the same sequence as live alone would have.
- **A session in the model:** each `begin` carries a floor, and the snapshot is at or above the floor and the applied
  watermark.
  - `read_your_writes`: a session's read after its commit sees that commit.
- `AxiomCheck.lean` lists the new theorems. `DifferentialTest` replays Java feeds against the model's.

---

## 7. Modules

| Module | Changes |
|---|---|
| `knowledge-storage` | The log kept for the feed window; a log reader from a position or a timestamp |
| `knowledge-txn` | `Shard.register` split (C-13); ID blocks from the generator (C-11); the applied records as a feed source |
| `knowledge-shard-runtime` | `Sessions`, `Feeds`, the query lane; the listen setting |
| **`knowledge-wire`** (new) | The protocol's records, topics and their codecs over rows, IR and IDs |
| **`knowledge-client`** (new) | The client runtime's entry, `ClientEngine`, `ClientTxn`, `Changefeed`, `CommitStream`, reconnection |
| **`knowledge-embedded`** (new) | `KnowledgeEmbedded`: a server and its client in one JVM |
| `knowledge-server` | Listens for clients (G1) |
| `knowledge-workload`, `knowledge-acceptance` | The workload through a client; a client acceptance binary; the client kill test |
| `knowledge-architecture` | The guards of §9 |
| `proofs/` | The feed and session lemmas (§6.7) |

---

## 8. Tests

- **Unit, deterministic:**
  - every wire record round-trips, and a record from the previous build reads (C-15);
  - pages, ID blocks, the feed's seam with a `ManualDriver`;
  - log retention by window.
- **The suites a third time:** through `Hosts`, as slice R did, with a third host. Each engine a suite opens is a
  client linked to a server runtime in the test's JVM (in-VM). `EngineTest` and `QueryTest` also run over loopback
  TCP.
- **Lost links:** a link cut at random points under a micro-commit stream and under interactive transactions
  (§1 item 4), with the integrity checker and the idempotency outcomes checked.
- **The feed checker:**
  - a feed against the log, for random workloads, table filters and subscription points;
  - with server restarts inside the window, and with a consumer slowed until its feed is dropped (§1 item 5);
  - `DifferentialTest` against the model.
- **Read-your-writes:** async commits followed at once by reads from the same session, across reconnections.
- **Latency:** `ClientLatencyTest`, alternating hosts as slice R's `CommitLatencyTest` does (§1 item 6).
- **Native:** the server and client binaries (§1 item 8).

---

## 9. Architecture guards (`knowledge-architecture`)

1. **Only the daemon, wire, client and deployable modules know the runtime:** `knowledge-wire`, `knowledge-client`
   and `knowledge-embedded` join slice R's list. No library does.
2. **`knowledge-client` depends on no server code:** not `-txn`, `-storage`, `-shard` or their runtime. A client is
   `knowledge-api`, `knowledge-wire`, the encoding and expression codecs, and the runtime.
3. **The wire's records declare a compatibility mode,** checked on every `@IntrabufMessage` in `knowledge-wire`.
4. Slice R's rules hold: no elektro-Q in engine modules, no testkit in main code, no constructed threads outside the
   testkit.

Each is shown red on a planted violation.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`.

| Step | What | Shown by |
|---|---|---|
| **W0** | The rulings on §4; G1 to G4 raised in the runtime's plan, and G1 built there; the feed and session lemmas in Lean | `lake build`, no `sorry`; the runtime's tests for accepted links |
| **W1** | `knowledge-wire`; registration as data (C-13); the message size found (G4) | Round trips of every record; registration from definitions passes the registration suite |
| **W2** | `Sessions`; the client runtime and `ClientEngine` over in-VM; pages; read-your-writes | The suites a third time, in-VM (§1 item 2); the in-VM latency |
| **W3** | The server listening over UDS and TCP; lost links, reconnection and resends (C-6) | §1 item 4 for interactive transactions; the TCP latency |
| **W4** | ID blocks; `CommitStream` and its in-flight limit | §1 item 4 for streams; the stream's throughput (§1 item 6) |
| **W5** | The log kept for the window; `Feeds`, replay and the seam; watermarks; `FeedLost` | The feed checker and `DifferentialTest` (§1 items 5 and 7) |
| **W6** | `knowledge-embedded`; the client acceptance binary; native; the client kill test | §1 items 3 and 8 |
| **W7** | architecture.md says what was built (§7.2, §8, §11.0, §11.4, §13, §15, §17 Q8 and Q18), with the measured latency | The docs say what was built |

As built in W0 (2026-12-06), which is done:

- **The proofs:** `proofs/KnowledgeProofs/Feed.lean` puts §6.7's lemmas on the commit model. A feed from `T` is the
  log's entries above `T`.
  - `mem_feed`, `feed_nodup` and `feed_ordered`: every entry once, in timestamp order.
  - `feed_seam`: replay then live gives the whole later feed.
  - `feed_final` and `feed_after_watermark`: once a read at `W` is servable, everything the log gains is above `W`.
  - `read_your_writes`: a read at or above a session's commit timestamp sees the commit in any later state.
  `lake build` is green, and `AxiomCheck.lean` finds only the standard axioms over 2,094 declarations in 15 modules.
  - **A change to §6.7's wording:** a watermark is a timestamp a read could be served at (the model's `canRead`).
    That is what `feed_final` needs, and it is what the Java's applied watermark is.
  - **Not proved:** that watermarks only rise. The feed sends the highest it has computed, so that holds by
    construction, not by the protocol.
- **The runtime's Q23** (its clean-slate.md §5.5, "Built"): accepted links, ruled A and built in `vexelray-runtime`
  (`fb9c22c`, `d750f89` and the spawner's echo, on its `develop`). How slice 5 uses each gap:
  - **G1.** The server's entry declares `@Accept(name = "clients")`, listening at the setting
    `accept.clients.address`. The client runtime's entry declares `@Connect(name = "server", to = "clients", up = ...,
    down = ...)`, connecting to `connect.server.address`.
    - A `Sessions` daemon hears each request with the `Peer` that sent it (`void begin(Begin b, Peer from)`), and
      answers that peer with a `PeerSender<T>`.
    - Each peer is a `LinkState` keyed `clients-<n>`; a client that reconnects is a new peer.
    - The two programs are matched at connect, by topic, direction and intrabuf schema; a mismatch is refused naming
      the topic.
    - Embedded mode is the same ends over `local:`.
  - **G2.** Nothing built, as expected. The client's outside threads send through a `Sender` and wait on a future
    completed by the reply its daemon hears (W2).
  - **G3.** Each peer has its own queue of `outbox` edges (256 by default) and its own writer. A full queue refuses the
    message and publishes `Overflow(peer, topic, "full", refused)` on the server's bus. It is a message, not an answer
    at the call. The feed daemon hears it and ends that client's feed with `FeedLost` (C-9).
  - **G4.** TCP and UDS frames are at most 64 MiB (`Link.MAX_FRAME`); in-VM has no limit. A larger message is refused
    as it is sent and reported as `Overflow(..., "too large", ...)`, and the link stays up. Nothing fragments. W1 still
    checks that a page of C-14's 1,000 rows stays well under it.
  - **Not as drafted:** a connect end lists what it carries, since its accept end is another program. An accept end
    carries what its daemons hear with a `Peer` and send with a `PeerSender`. Only a daemon may do either.

As built in W1 (2026-12-07), which is done:

- **`knowledge-wire`** holds the protocol's records, each named `knowledge.wire.<Record>` with an edge topic:
  - 25 requests, BACKWARD, listed in `Wire.UP`. Each carries `@IdempotencyKey long id`, unique in its session, and
    `@Deadline long within`, the milliseconds the client waits for the answer.
  - 15 replies and feed records, FULL, listed in `Wire.DOWN`. A reply carries its request's id. A feed record
    carries `seq`, its number in its feed.
  - 19 parts that both directions use, such as definitions, rows and outcomes. They are FULL, because a FULL record
    may contain only FULL ones.
  - `Specs` converts each engine value to its record and back.
  - The module knows the runtime only through two annotations from its `-api` module. It depends on `-api`, atchung
    and intrabuf, and on nothing that the runtime's current refactor touches.
- **Not as §6.1 drafted:**
  - `Alter` carries a `Ddl` and `Describe` asks for a definition by name, since the drafted names clash with the API's
    own types.
  - `SpaceAt` is added, for `Txn.embedding`, which §6.1 left out.
  - The client numbers its own transactions, cursors and feeds, so it can send the next request before the answer
    arrives.
  - `Insert` carries the ID the client took from its block, or none, in which case the server allocates one (C-11).
  - A row carries its column types, one code a byte, so it decodes without the catalog. The server still checks the
    types against the catalog.
- **Not on the wire yet:** `reparent`, `under`, `promote`, `extension`, `demote` and typed queries. The client
  encodes entities itself, but the hierarchy and extension calls need the server's help. W2 decides how; any request
  it adds is a minor version of the wire.
- **C-13, registration as data:**
  - `Definitions` in `knowledge-api` holds a schema's tables, graphs and spaces, without codecs. The new
    `Engine.register(Definitions)` runs the same schema transaction, checks and outcomes as `register(Schema)`.
  - `Shard.register(Schema)` is now `register(Definitions.of(schema))`, followed by keeping the codecs if it
    commits.
  - `RegistrationAsDataTest` runs the registration suite a second time through definitions. It also shows that
    definitions alone create tables but let no entity be written.
- **G4, measured** (`WireTest`):
  - A page of 1,000 ordinary rows of about 60 bytes is 63 KiB.
  - A stored row is at most 16 MiB, since it is written in one commit and a commit's log record
    (`LogConfig.DEFAULT`) is at most 16 MiB. A thousand such rows would not fit a frame.
  - So a page also stops once its rows pass `Wire.PAGE_BYTES` (16 MiB), holding at least one row. The worst page,
    just under the budget and then a 16 MiB row, is 31 MiB, under the 64 MiB frame.
  - A query whose IR or single output row is over a frame by itself is refused by the runtime as too large. The
    server answers it with `Refused` (W2).
  - `Wire.MAX_FRAME` copies the runtime's `Link.MAX_FRAME`, so that the wire depends only on the runtime's
    annotations. A change to the runtime's limit must be copied here.
- **C-15:** `knowledge-wire/src/test/resources/golden` holds one payload of each record, which `WireTest` reads back.
  A dev build refuses a payload whose structure has drifted (`SNAPSHOT_DRIFT`), so after a deliberate change to a
  record, the golden files are written again with `-Dwire.golden=write`. Which builds must read each other is still
  decided at the first release.
- **Guards (§9):**
  - `knowledge-wire` joins the modules that know the runtime.
  - Guard 3 is built: every intrabuf record in `knowledge-wire` declares BACKWARD or FULL. It is shown red on a
    record that leaves the mode out and on one that says STRICT.
  - Guard 2 waits for `knowledge-client` in W2.

As built in W2 (2026-12-07), which is done:

- **`Sessions`** (`knowledge-shard-runtime`, started by `SessionsStarter`) is as §6.2 drafts, except:
  - Queries and scans run on the daemon's own thread. The `queries` lane comes with W3, so a long query holds up the
    other sessions until then.
  - A request that throws is answered with `Refused`, carrying the `EngineException`'s text. A malformed request is
    refused the same way, since nothing that comes off the link is trusted.
  - A refusal has a kind: `too large` for a query over its row limit, which the client throws as `QueryTooLarge`,
    and `refused` for the rest, an `EngineException`. Either is thrown again on the caller's thread.
  - A commit is sent with `commitAsync`. Its outcome is sent from the thread that completes the future, as a send
    from outside the daemon's round.
  - A row is checked against the catalog's types before it is decoded.
  - Its mailboxes and the client's hold 4,096 messages, since an application may have many commits in flight.
- **Requests added to the wire**, both BACKWARD and appended to `Wire.UP`:
  - `Reparent(txn, rowId, parent)`.
  - `Snapshot(txn)`, answered with `Began`. A read-committed transaction's snapshot moves with each statement, so the
    client asks rather than keeping the one from `begin`.
  - `Describe` gains the kinds `classifier` and `index`: the table whose IDs have a classifier, and the table an index
    is on.
  - A commit's key is never empty, so an empty key on the wire means none, and no idempotency row is written. The
    client-made key of C-6 comes with resends, in W3.
- **The entity calls are the client's** (W1's open question). The client keeps the schema's codecs and maps a type's
  generated column order to its table's stored order, as the shard's registry does:
  - `put` is an `Insert` under the entity's own ID; the server checks the ID is the table's and writes it whether or
    not it exists.
  - `get(Ref)` and `delete(Ref)` find the table by the ID's classifier (`Describe`, cached).
  - `newRef` is `Ids(table, 1)`. ID blocks came with W4, and `newRef` takes from them.
  - `promote` is an `Update` of the extension's table under the base's ID; `extension` a `Get`; `demote` a `Delete`.
  - `under` is a `ScanUnder`, decoded by the type.
  - A typed query is its relational query, decoded here. With one scope, the rows are the source's stored rows and
    their IDs; with more, the source's columns are `<table>.<column>` and its ID `<table>.id`.
  - Stored definitions are cached until this client changes the schema. A column another client adds is seen once this
    client registers or alters again.
- **`knowledge-client`**:
  - `ClientRuntime` is the entry: one daemon, `ClientLink`, and a connect end `server` to `clients`.
  - `ClientLink` sends each request through a `Sender` from the caller's thread (G2 holds: a send outside a round is a
    publish), and completes the caller's future when the reply naming it arrives. A refusal fails it with an
    `EngineException` carrying the server's text, and a link that drops fails every request still waiting.
  - `ClientEngine` and `ClientTxn` implement the API, each call one request and a wait of at most 60 s.
  - Cursors are fetched a page at a time; a cursor closed before its last page closes the server's.
  - Read-your-writes: the client keeps the highest commit timestamp it has seen, from its commits and schema
    changes, and sends it with each `Begin` as the floor. The server refuses a snapshot below it. A begin at a trusted
    snapshot carries none.
- **G5, found: nothing launches a runtime in the background, in process, for production code.** `Headless` blocks
  its caller's thread, and `Runtimes`, which does not, is the runtime's test harness in `-link`. So
  `KnowledgeClient.connect` (§6.3) is not built. `ClientEngine.over(wiring, stop)` takes a client runtime the caller
  launched, and the tests launch it with `Runtimes`. Raised with the runtime after its refactor; until then W3 and W6
  launch the same way.
- **G6, found: the runtime's processor refuses `Sessions` compiled in a library.** It checks that a daemon taking a
  `Peer` is in a runtime with an accept end, even where the compilation has no entry. That is a fault in the
  runtime's `Network` (its peer checks lack the guard that a model is complete), from Q23's own commit. The runtime is
  mid-refactor, so it is not fixed there now: `knowledge-shard-runtime` is compiled without the runtime's processor,
  and its pom says why. The fix goes to the runtime with G5, and the processor comes back.
- **The suites a third time** (§1 item 2): `knowledge-server` runs the testkit's suites in a third surefire execution,
  `suites-over-client`, on `ClientHost`. Each engine a suite opens is a `ClientEngine`, linked over in-VM to the same
  shard runtime `DaemonHost` uses, which now also holds `Sessions` and an accept end. A compilation holds one runtime
  entry, so one test runtime serves both hosts.
  - The suites hold an `Engine`, not a `ShardEngine`. `Hosts` picks the host by `-Dknowledge.host`.
  - What needs the engine in process goes through `Hosts.inProcess`, which skips the test on the client: forcing the
    planner's choice (`GraphFuzzTest`, `QueryFuzzTest`, `VectorFuzzTest`, and some of `HopTest`, `VectorQueryTest`
    and `VectorIndexPluginTest`) and reading the shard's vector counters.
  - All 104 tests pass on each of the three hosts. Over the client, 7 are skipped as needing the engine in process.
  - **Pacing, found:** a daemon parks for a frame after each batch, 30 Hz by the runtime's headless pacing, so a
    request and its reply waited about 33 ms and a transaction of 500 inserts ran past its deadline. `Sessions` and
    `ClientLink` are paced back to back (`@Daemon(frame = BACK_TO_BACK)`), since a caller waits on every answer;
    the 500 inserts then take 94 ms. Whether a busy server wants a short frame instead is W3's question.
  - A test that compared the audit record by identity (`QueryTest`) compares it by value across a link.
- **The in-VM latency** (§1 item 6, `ClientLatencyTest`, both hosts open at once and measured in alternating rounds,
  1,000 of each per round over three rounds, default settings on a real directory):
  - In its own runtime: a lone commit median 1.79 to 1.85 ms (p99 3.2 to 3.3 ms), a point read median 0.001 ms
    (p99 0.01 ms).
  - Through the client over in-VM: a lone commit median 1.64 to 1.66 ms (p99 3.0 to 3.4 ms), a point read median
    0.040 to 0.046 ms (p99 0.11 ms).
  - So an ask costs about 0.04 ms over in-VM, inside C-16's first guess of 0.2 ms. A commit is the log's force, and
    is no slower through the client: two runs, three rounds of 1,000 each.
  - C-16: measured, not yet bounded. The bounds are the author's, from these numbers and W3's over TCP.
- **Guards (§9):** guard 2 is guard 1 over `knowledge-client`, which may name the wire, the codecs and the API, and no
  server package. It is shown red on a class naming `ShardEngine`. `knowledge-client` joins the modules that know the
  runtime, and the modules above the wire may name it.

As built in W3 (2026-12-07), which is done:

- **The server listens.** The shard-replica runtime holds `Sessions` and the accept end `clients`, at the setting
  `accept.clients.address`: `tcp:<host>:<port>`, `uds:<path>` or `local:<name>`. Given to the server, the setting
  reaches the shard it spawns, as `knowledge.dir` does. Without it, the end listens on loopback TCP at a port the
  system picks, and logs which.
  - **Not as §2 drafted:** the setting is the runtime's own name for it, not `knowledge.listen`. The listening end
    is on the shard's runtime, where the sessions are (C-2), not on the server's.
  - `ServerClientsTest` shows it: the server spawns its shard as a child process, and a client runtime it did not
    start connects, over TCP and over UDS, writes a row, and reads it back.
- **A commit lost with its link is settled, not resent** (C-6). The transaction lived in the session the link was,
  so there is nothing to commit again. The client instead sends `Settle(key)`, a new request (BACKWARD, appended to
  `Wire.UP`), and the server calls `Shard.settle(key)`:
  - `settle` submits an ordinary commit of nothing, under the key, at the snapshot `Timestamp.ZERO`.
  - If the key was decided within the window, the sequencer answers with a `Duplicate` (the model's `resubmit`), and
    the client gets the first outcome.
  - If not, the sequencer refuses it as past its deadline and records the key with that outcome. A commit under the
    key still on its way, sent before the cut, is then answered as a duplicate and applies nothing. The client is
    told `not applied`, a new refusal kind.
  - Whichever of the two the sequencer decides first is the only one that can apply, so a commit applies at most
    once, and the client always learns which. **The commit protocol is unchanged**: a commit at any snapshot, past
    its deadline, is already the model's.
  - A key decided longer ago than the window is forgotten, so the client does not settle a commit sent more than
    5 minutes before. That one fails as unknown, as C-6 says.
- **Every commit has a key** (C-6). A caller's key is used as given. Otherwise the client makes one: a random 8-byte
  prefix for the client, then a count. So every commit through the client writes an `$idempotency` row.
- **The client after a cut** (`ClientLink`). The runtime's connect end reconnects with backoff, and holds what is
  sent meanwhile. Each connection is a new session on the server, so:
  - The client numbers its sessions. A transaction or cursor belongs to the one it began in. A request for an
    older session fails at once with `link lost`, and closing it sends nothing.
  - What was waiting when the link dropped fails with `link lost`, except commits, which are settled once the link is
    back. A schema change says that whether it was applied is unknown.
  - **A begin held across the cut** reaches the new session after the client has given it up, and would open a
    transaction nobody closes. The client abandons it when its `Began` arrives. Found by the lost-link test, which
    first left two transactions open on the server.
  - A begin, or anything else not of a session, made while the link is down waits for it, up to the call's
    deadline.
- **Lost links lose nothing** (§1 item 4, interactive transactions; `LostLinkTest`).
  - Eight threads run transactions of three rows each, through a TCP relay the test cuts ten times at random points.
  - Each run: 1,000 to 2,600 transactions, 35 to 65 commits settled, and 0 to 4 settled as not applied.
  - Every transaction's rows are all there or none: nothing is half-there, and nothing is there twice. Every
    acknowledged commit is there. Every commit refused, settled as not applied, or lost before it was sent is absent.
  - No transaction ends unknown. Eleven connections, one per session. Afterwards the server holds no transaction
    open (`Shard.openTransactions`, new).
  - It passed twelve runs in a row with different seeds; `-Dknowledge.cuts.seed` repeats a run's cut timings.
- **The suites over TCP** (§1 item 2, §8): a fourth surefire execution, `suites-over-tcp`, runs `EngineTest` and
  `QueryTest` on `ClientHost` with `-Dknowledge.client.over=tcp`. `ClientHost` takes `tcp`, `uds` or `local`. Both
  pass: 15 tests, one skipped as needing the engine in process. The suites over in-VM: 105 pass, 8 skipped; the new
  `EngineTest` case for `Shard.settle` is the eighth.
- **The TCP latency** (§1 item 6, `ClientLatencyTest`, four runs, now with a third engine over loopback TCP):
  - Point read: median 0.067 to 0.077 ms (p99 0.14 to 0.17 ms) over TCP, against 0.038 to 0.071 ms over in-VM and
    0.001 ms in the engine's own runtime.
  - Lone commit: median 1.63 to 1.73 ms over TCP, 1.61 to 1.74 ms over in-VM, and 1.86 to 1.91 ms in its own
    runtime. A commit is the log's force, and the key's row costs nothing to see.
  - So an ask costs about 0.07 ms over loopback TCP. C-16: measured, not yet bounded; the bounds are the author's.
- **Not built:**
  - **The `queries` lane.** A runtime job takes only immutable messages, and only a daemon may answer a peer, so a
    lane cannot be handed the open transaction a query reads in (G7). A long query still holds up the other
    sessions.
  - **Pacing (W2's question).** `Sessions` stays back to back. The runtime parks a daemon only between batches, and
    one that had a quiet frame hears a message at once. So back to back costs nothing idle, and under load each batch
    is taken as soon as the last is done. A short frame would batch more under load, but it would add up to a frame
    to every request. That is a choice to make from a load test, not from these numbers.
- **G8, found:** an accept end given port 0 cannot tell its runtime's parts which port it bound. Tests choose a free
  port first.

As built in W4 (2026-12-07), which is done:

- **`CommitStream` is the engine's interface, not the client's** (§3: one interface, its differences over a link
  documented on it). `knowledge-api` gains `Write` (a whole row put under its ID, whether or not it exists, or a
  delete), `CommitStream` and `Engine.stream()`.
  - `send(writes, options)` answers the future of the outcome. What the engine refuses, such as a row that does not
    fit, fails the future, and nothing of the commit is applied. Empty writes or a stamp (C-12) throw.
  - `newId(table)` gives a new ID, from the client's block over a link.
  - **Not as §6.3 drafted:** the stream is also built in process (`ShardCommitStream`). Each micro-commit there is a
    transaction at the engine's snapshot now, with at most `INFLIGHT` (1,000) open per stream. So an application
    streams the same way embedded, remote or in process, and the throughput below has an in-process stream to
    compare against.
- **Micro-commits on the server** (C-10, C-12). `Sessions` hears `Stream`. Each one's writes are applied to a
  transaction at the engine's snapshot now, and committed by its key without holding the thread. The outcome goes
  back as `Streamed`.
  - A session has at most `knowledge.stream.inflight` (1,000, `SessionLimits`, provided by `SessionsStarter`)
    without an outcome. One past it is refused, since the daemon does not wait. The client never sends one past it:
    a semaphore on `ClientEngine` holds all its streams to the limit, and `send` waits for one to end.
  - A put's ID must be its table's, or for an extension's table its base's (`Sessions.idOf`, which `Insert` now
    uses too). So a client cannot write one table's row under another's ID.
  - **Not as C-10 drafted:** a micro-commit carries no snapshot of its own yet. It commits at the server's snapshot
    when it arrives, so a stream of blind writes conflicts only with what commits in between. A snapshot from the
    client's working copy is the feed's watermark, which W5 builds; W5 decides how the server checks it.
    *Built in W5:* `CommitStream.send(snapshot, ...)`, checked as W5 says.
- **A lost link resends a micro-commit whole** (§1 item 4, C-6). A `Stream` holds its whole write set, so unlike an
  interactive commit (W3's settle) it is sent again, under the same key, once the link is back. The server applies
  it once, whichever copy the sequencer decides first.
  - A resend answered as `Duplicate` was decided before the cut, so the client gives its caller the first outcome.
  - One sent more than 5 minutes before fails as unknown, as a settle does.
  - A request for a block of IDs is sent again too. A block the cut took is a gap.
- **ID blocks** (C-11). The client holds a block per table (`IdBlocks`, 256 IDs). It asks for the next block once
  half of one is taken, so only an empty block waits. `Txn.insert`, `Txn.newRef` and `CommitStream.newId` take from
  it.
  - **An insert does not wait for its answer.** The client knows the ID, so `insert` and `put` send and return.
    The transaction's next call first waits for every such answer, at most 256 open at once, and throws the first
    refused, naming it, before that call is made. A commit waits for them first, so it never commits without a row
    its caller thinks it wrote.
  - What the client can check, the row's types and `NOT NULL`, still throws from the insert. What only the server
    can, such as a reference's target, throws from the next call. `Txn.insert` says so.
  - **The server keeps no lease.** An ID the generator allocated is unused until written, whoever writes it. The
    server writes a block's ID as it writes a put, reading first, so a client cannot overwrite a row by passing its
    ID as new. That is one read per insert, small next to a round trip. So a block outlives a lost link, and one
    forgotten when the client changes the schema is a gap, as an abort's is.
  - `Shard.ids` refuses an extension's table, whose rows have their base's IDs.
- **Tests:**
  - `IdBlocksTest` (`knowledge-client`, deterministic) plays the server by hand. It checks:
    - the next block is asked for at half;
    - never two at once;
    - an empty block waits, up to its deadline;
    - a refused block is thrown only once none are left;
    - a forgotten block is a gap.
  - `EngineTest` gains two cases, on every host:
    - micro-commits each end on their future, a caller's resend by key is a `Duplicate`, and a refused one applies
      nothing;
    - an insert refused by the engine alone throws from the insert or from the next call, and is never committed.
  - Suites over in-VM: 107 run, 99 pass, 8 skipped as needing the engine in process. Over TCP: 17 run, 16 pass,
    1 skipped.
  - The full build found one difference: an insert into an extension's table was refused by the client before the
    engine could say the table is one only it writes. Such an insert now asks, as before blocks, so the engine refuses
    it with its own reason.
- **Lost links, for streams** (§1 item 4, `LostStreamTest`).
  - Four threads stream micro-commits of three rows each through one `CommitStream`, through the W3 relay, cut ten
    times at random points.
  - Each run: 6,000 to 7,500 micro-commits, every one committed. About 1,000 were sent again, nearly all answered as
    decided before the cut.
  - Every micro-commit has an outcome, none unknown. Every one is whole and once. Afterwards the server holds no
    transaction open.
  - `LostLinkTest` still passes, now with inserts that do not wait. A lost link is often met first by an insert,
    whose error names it.
- **The stream's throughput** (§1 item 6, `StreamThroughputTest`): 10,000 commits of one row, three alternating
  rounds, default settings on a real directory, four runs:

  | | Commits/s |
  |---|---|
  | 16 threads in process, a transaction of one insert each | 5,700 to 10,600 |
  | One stream in process | 22,000 to 31,000 |
  | One stream through the client over in-VM | 9,200 to 17,700 |
  | One stream through the client over loopback TCP | 10,400 to 15,200 |

  - So a client's stream is about as fast as 16 threads in process, or faster: C-16's first guess.
  - It runs at about half an in-process stream. The difference is the one `Sessions` thread, which decodes, checks
    and applies every micro-commit.
  - C-16: measured, not yet bounded. The bounds are the author's.

As built in W5 (2026-12-08), which is done:

- **The log kept for the window** (§6.5, C-8). `VersionStore` no longer deletes a flushed segment at open, takes any
  number of log pins (it keeps from the lowest), and deletes oldest first. `logSegments()` and `readLog(segment)` read
  what is kept, the open segment leniently.
  - **Not as §6.5 drafted:** the manifest records no first kept segment. Nothing is deleted at open, and the pin
    decides from then on, so there is nothing to record.
  - `knowledge.feed.window = 0` keeps only what is not yet flushed: a feed reaches back that far, no further, and one
    from before it is refused (`feed too old`).
- **`FeedLog`** (`knowledge-txn`), each shard's source of feeds.
  - The sequencer tells it each published batch, under its lock, as it tells the vector step.
  - A tap opened from *T* replays the log up to the last record told, a segment at a time, then takes what is told
    after: the seam of `feed_seam`.
  - **The window's pin:** the first segment holding a commit younger than the window, and no later than any tap still
    replaying. It never falls. The floor is the newest commit of the segments it has passed; at open, just below the
    first kept segment's first commit. A tap from below the floor is refused.
  - A tap holds at most `knowledge.feed.buffer` changes (10,000). Past it the tap is lost, never waited for, and its
    reader opens it again from where it reached.
- **The in-process feed** (`ShardFeed`, `Engine.feed(FeedOptions)`). It gives a commit only once the applied watermark
  reaches it, decodes rows by the schema at the commit (cached until a catalog write), and gives a `Watermark` as the
  applied watermark rises past what it has given. With a snapshot it first gives the rows at its start as `Rows`
  pages, then `Watermark(start)`.
- **The server's feeds** (`Feeds`, §6.2, C-9). A daemon of its own hears `Subscribe` and `Unsubscribe`, answers
  `Began` with the feed's start, and sends `Changes`, `Watermark` and `FeedLost`, each numbered in its feed. The shard
  wakes it as a batch is published; it sends at most 256 records of a feed a round, then wakes itself again.
  - **Not as drafted, its own daemon.** `Sessions` runs back to back, and the processor refuses a back-to-back daemon
    that wakes itself. `Feeds` has a frame of 1 ms, which is what a commit can wait.
  - **A slow client** (C-9). A record the client's link cannot take is refused by the runtime and reported as an
    `Overflow`, which a daemon cannot hear (G9). So the numbers tell: the client sees a gap and subscribes again from
    where it reached. For a gap at the end to be seen, every `knowledge.feed.every` (100 ms) each feed sends its
    watermark again, even if it has not risen.
  - The snapshot's rows go as `Changes` at the start, ended by `Watermark(start)`.
- **The client's feed** (`ClientChangefeed`). It queues what its link hears, at most 10,000 events. It subscribes
  again, as a new feed number, from where what it queued reached, on a gap in the numbers, `FeedLost`, a dropped link
  or a full queue, once its caller has read what is queued. A feed still in its snapshot subscribes again with it and
  skips the rows it has. Each commit and watermark raises the session's floor (C-7).
- **A micro-commit's snapshot** (C-10, the decision W4 left). `CommitStream.send(snapshot, writes, options)` carries
  one, normally the feed's position. The server takes it as given if it is at or below the applied watermark and no
  further back than the deadline X (`Shard.beginApplied`); otherwise it is refused. It needs no trust: a snapshot that
  old is refused anyway, and one at or below the watermark is a snapshot any transaction could read at.
- **Tests:**
  - `FeedTest` (`knowledge-testkit`), seven cases, in process and on the daemon host, over in-VM and over TCP:
    - the checker: 4 writers, 8 feeds from different starts, some read slowly. Each gives every commit above its
      start, once, in order, with what each wrote, and no watermark falls or passes a commit given after it;
    - a restart inside the window, the feed reopened from its position;
    - beyond the window (window 0): `feed too old`;
    - an unknown table refused;
    - `withSnapshot`: the rows at the start, then the changes;
    - a slow consumer with a buffer of 20, taken up again with no gap;
    - a micro-commit at the feed's position commits; another at the same position over the same row conflicts; one
      above what the shard has applied is refused.
  - `LostStreamTest` reads a feed through its ten cuts: every micro-commit (6,200 to 7,300 a run) given once, in
    order, with its three rows, the feed subscribing again at least once a cut.
  - `SlowFeedTest` (`knowledge-server`): 30,000 micro-commits nobody reads, then read. Every one given once, in order,
    after one resubscribe.
  - **`DifferentialTest`** (§1 item 7) gains `subscribe` and `feed`. `Differential.lean` gives the model's feed as
    `feed_seam` composes it, the log at the subscribe then what it gained, and the watermark as the highest timestamp
    `canRead` allows. The Java opens taps on a `FeedLog` fed by the sequencer. 2,000 histories, the same line for line,
    feeds read between a batch's decision and its force included.
As built in W6 (2026-12-17), which is done:

- **G5 and G6, built in the runtime** (`vexelray-runtime` `0fa87b8`, on its `develop`):
  - `Background.launch(wiring, within, args...)`, in its `-host`, runs a runtime on a thread of its own and returns
    once it runs. The process stays the application's: no fault policy, no signal hook, and no exit when the runtime
    ends. A start that fails says its status or its cause, and one that takes too long is stopped.
  - The peer checks let a library of parts hear with a `Peer`. `knowledge-shard-runtime` is compiled with the
    runtime's processor again.
- **`KnowledgeClient.connect(address)`** (§6.3) launches the client runtime in the background and answers a
  `ClientEngine`. Closing the engine closes the runtime. A second form takes the client runtime's settings. A server
  that does not answer, or refuses the client, is an `EngineException`.
- **`knowledge-embedded`** (§6.6): `KnowledgeEmbedded.start(dir)`, or `start(settings)` with the server's settings as
  its command line gives them.
  - It launches the production server runtime with `spawn.shard.in=same`, listening at an in-VM address of its own, so
    one JVM may hold several engines.
  - Closing the engine closes the client, then the server, which closes the shard.
  - **Not as drafted:** the listening setting is the runtime's `accept.clients.address`, not `knowledge.listen`.
  - **What an application should know:** the runtimes' threads keep its JVM running until the engine is closed. A JVM
    that exits with it open is a killed one to the shard, which recovers. The runtime's watchdog halts the process on a
    stall, the application with it. The server's `Supervisor` prints the shard's status and the link's state to the
    application's standard output.
- **The client acceptance binary**, `knowledge-client-workload` (`ClientWorkload`, in `knowledge-workload`): the
  acceptance workload on an engine at a server's address, or `embedded:<dir>`. `Workload`'s phases and the kill test's
  writer are public for it. `-Pnative` builds it and the server's binary, `knowledge-server`, beside
  `knowledge-workload`, all with empty reachability config.
- **Guards:** `knowledge-embedded` joins the modules that know the runtime. It may name the server, the client and the
  API, and nothing beneath them.
- **Tests:**
  - `KnowledgeEmbeddedTest` (§1 item 3): the acceptance workload, each phase on an engine started since the last; no
    thread left after closing; two engines in one JVM; a shard that cannot open fails the start.
  - `ClientWorkloadTest` on the JVM, and `ClientWorkloadNativeTest` on the native binaries (§1 item 8): the workload
    against the server binary over UDS and over TCP, each phase on a server killed and started again since the last, and
    embedded.
  - The client kill test: three clients in turn, each killed while committing as fast as it can, against one server,
    which stays up. Every acknowledged row is there, in whole commits, on that server and on one started again on its
    files. Over TCP on the JVM, and over UDS and TCP natively.
  - `mvn -Pnative verify` passes: 650 tests, 10 of them skipped.
- **Still open:** C-16's bounds (the author's), and G7, G8 and G9 in the runtime.

As built in W7 (2026-12-17), which is done:

- **architecture.md says what was built,** in an *As built in slice 5* part of each section that changed:
  - §7.2, micro-commits, with the stream's throughput;
  - §8, read-your-writes and the outcome a lost link leaves;
  - §11.0, sessions, the client and embedded mode, with the latency of a read and a commit;
  - §11.4, changefeeds;
  - §13, the deployment modes and the protocol;
  - §14's module list, §15's slice table, and §17 Q8 and Q18.
- **Found while writing it: a session could claim trust.** `Sessions.begin` built the transaction's options from the
  client's `Begin` as given, so a client that said it held `TRUSTED_CLOCK` or `COMMIT_PRIORITY` got it. Its snapshot
  and commit stamps were honoured, and its commits ranked first. C-12 and §3 say every session is untrusted until M6.
  `EngineTest`'s case for trusted snapshots passed over the client, which showed it.
  - **Fixed:** a begin that claims either privilege is refused, naming it. A micro-commit carries no stamp, and the
    client refuses one before sending.
  - The trusted-snapshot case now checks the refusal on the client's hosts, and the window in process.
- **The slice:** §1 holds, except that item 6's numbers are measured and not yet bounded (C-16). Those bounds are the
  author's to set.
- **C-16 ruled** (the author, 2026-12-17): at twice the measured numbers. The tests now hold each median through the
  client within twice the worst median measured: a point read 0.142 ms over in-VM and 0.154 ms over TCP, a lone
  commit 3.48 ms and 3.46 ms; and every round of a stream at least half the slowest measured, 4,600 commits/s over
  in-VM and 5,200 over TCP. Each bound is a system property (`knowledge.latency.read.vm` and the like), for a slower machine.
  Four runs after: read medians 0.039 to 0.073 ms, commit medians 1.38 to 1.77 ms, and the slowest stream round
  6,572 commits/s over in-VM and 7,587 over TCP. So §1 holds whole.


After the slice, 2026-12-17: **G7, G8 and G9 fixed** in the runtime (their rows in §5 say how), and used here.

- **G7, local job requests with a trusted handle** (ruled by the author). A query goes from `Sessions` to `QueryJob`
  in a `RunQuery`, on a `@Local` topic, with the session's transaction and the decoded plan. The transaction is busy
  until the `QueryRan` comes back: another request for it is refused, as a client never sends one while it waits.
  One abandoned meanwhile, or whose session ends, is closed when the reply comes. Scans stay on the `Sessions`
  thread, a page at a time.
  - `QueryLaneTest`: a join of 4,000 rows with itself, every pair filtered to none, took about 2.3 s. Meanwhile
    another session read about 17,500 rows one at a time, the slowest in 3.5 to 3.8 ms. A session lost while its
    query runs keeps its transaction open until the query ends, and no longer.
  - `knowledge-vouch` is compile time only: on the processor path of the six modules that run the runtime's
    processor, and in no binary.
- **G9:** `FeedOverflowTest` reports an overflow as the accept end would, and the client takes its feed up again with
  no gap. **G8:** the client tests give the server port 0, and connect where its accept end says.

---

## 11. Risks

- **Round trips make interactive transactions slow over a network.** One ask per call is honest but costly at a
  millisecond a round trip. The answers are micro-commits and queries, which do much per message. Batching `Txn`
  calls is a later optimisation, if the numbers ask for it.
- **The feed window costs disk.** Five minutes of log under a heavy write load can be large. The window is a
  setting, reported by the shard, and 0 turns it off.
- **The seam between replay and live.** A commit applied while a feed switches from the log to live records could be
  lost or repeated. It is taken under the sequencer's publish, proved in the model (`feed_seam`), and attacked by the
  feed checker with the switch delayed.
- **Sessions that leak.** A client that vanishes without its link noticing holds transactions open, and so holds back
  version GC. The link's heartbeat ends it, and each open transaction is still bounded by X.
- **G1 was real work in the runtime,** and R6b waits on the same thing. Built in W0, so it no longer holds up W3. What
  remains is that the engine is its first real user: a gap found in W2 or W3 goes back to the runtime as G1 did.

---

## 12. After this slice

**M6** puts authentication on the session and privileges on its requests. That lifts C-12's "every session is
untrusted", and lets row-level security filter queries, traversals and vector search. **Slice 6** builds priority
transactions and asynchronous embedding versions. Its embedders are clients that read this slice's changefeed and
write with its micro-commits. Together they close M7 and the MVP.
