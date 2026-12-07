# Slice R: the shard on `vexelray-runtime`

Status: **done** 2026-12-06: planned 2026-11-30, its decisions ruled as recommended by the author the same day (§4); W0 and W1 done 2026-12-04, W2 to W5 2026-12-05, W6 2026-12-06. This is the slice [architecture.md](../architecture.md) §15 lists as **R**:
the shard hosted by `vexelray-runtime` daemons. It is also where the runtime's own milestone R6
([clean-slate.md](../../../vexelray-runtime/docs/plans/clean-slate.md) §4.1) starts. What is built, the decisions it
needs, the order to build it in, and how each step is shown to be done.

Slices 1 to 3 built a single-node engine as libraries that own no threads. Its long-running work is four
`Step`s that something else calls: the **sequencer**, **flusher**, **compactor** and **builder**
(`Shard.steps()`). Today the testkit's `LocalDriver` calls them, polling on plain threads, and so does the acceptance
binary. This slice hands those steps to daemons. A shard becomes a **shard-replica runtime**. A **server runtime**
spawns it, either in its own JVM or as a child process, chosen by a setting. The native binary runs on daemons with
empty reachability config.

The runtime finished R5 on 2026-11-30: daemons, settings, `All<T>`, providers that close, lifecycle hooks, spawning
in-JVM and as a child process from the same binary (`--runtime`), restarts, and Q7's rule for what a link carries.
That is everything this slice needs from it, and §5 lists the few places where it is thin.

It needs no protocol change, so there is no proof step: no commit, read or recovery rule changes, only which thread
calls the steps.

---

## 1. Done when

All of these are green, checked by tests, not by eye:

1. **The bar.** `mvn verify` on `develop` passes, including the architecture guards with this slice's changed rules
   (§9), each shown red on a planted violation.
2. **No polling.** Every step runs on a daemon that is parked on its mailbox while the step has no work. A shard that
   is idle for ten seconds calls no step, shown by counting step calls.
3. **The same answers.** The slice 1–3 suites that run on `LocalDriver` (the engine, entity, index, query, anomaly
   and integrity tests) pass again with the shard hosted by daemons, through the two-runtime harness (`Runtimes`). The
   history checkers find no anomaly.
4. **Commit latency holds.** A lone synchronous commit on daemons is within 1 ms of the same commit on `LocalDriver`
   (median over 1,000, same machine), and a commit storm's throughput is within 10%. Measured and recorded here,
   not just asserted.
5. **Native, both placements.** `mvn -Pnative verify` builds one binary, with empty reachability config, holding the
   server and shard-replica runtimes (§4, R-3). Its workload passes with the shard in the server's process
   (`spawn.shard.in=same`) and as a child process (`spawn.shard.in=child`).
6. **Killed and restarted.** Slice 1's kill test, made to drive the runtime: the shard runs as a child process with
   restarts. The test kills the child's process mid-workload. The server reports the loss and restarts it. The
   restarted shard recovers, its status reaches the server, and every acknowledged row is there. The test reads the
   acknowledgements from the child's output, which the parent relays.

---

## 2. Scope

**In:**

- `knowledge-shard-runtime`: the daemons that host the four steps, the providers that open and close the shard, the
  settings, and the status a shard reports upward. A library of parts with no entry of its own.
- A wake signal in the libraries (§6.1). This is the only library change: work queued for a step tells whoever
  runs the step. `LocalDriver` and `ManualDriver` keep working unchanged.
- `knowledge-server`: the server runtime's entry, which spawns one shard-replica runtime and hears its status.
- The shard-replica runtime's entry and its status record, the first engine messages to cross a link.
- `All<IndexPlugin>`: the index registry, contributed by starters instead of the code in `Shard` that names
  `BTreeIndex.PLUGIN` (architecture.md §10).
- The acceptance binary on daemons instead of `LocalDriver`.

**Out, and where it goes:**

| Not in slice R | Where |
|---|---|
| An application talking to the engine over a link (`knowledge-wire`, `knowledge-client`) | M7. Until then, code that uses the `Engine` runs inside the shard-replica runtime (R-2) |
| `knowledge-embedded` as a library an application calls | M7, as the client over the in-VM transport. Slice R's in-JVM placement is the same runtime with `spawn.shard.in=same` (R-2) |
| The gateway and index-node runtimes | M7 and M10 |
| Several shard replicas per machine | M9, on the runtime's spawn count (§5, G2: built) |
| Raft, a three-node cluster, replication | M8 (R-1) |
| The daemons talking only by messages inside a shard | M8. In slice R the four step daemons share one `Shard` object, as `LocalDriver`'s threads do today (R-4) |
| The diagnostics link (ottermate, the Inspector) | Later. It waits on the split of `vexelray-gui-automation` (CLAUDE.md, *The siblings*) |

---

## 3. Rules that hold for the whole slice

The earlier slices' rules hold unchanged: libraries own no threads, there is no reflection or runtime discovery, the
outside is behind interfaces, and every file format is versioned and checksummed. In addition:

- **Only the daemon and deployable modules know the runtime.** `knowledge-shard-runtime`, `knowledge-server` and
  `knowledge-acceptance` may reference `dev.vexelray.runtime`; no library may. No engine module names elektro-Q:
  links are the runtime's, in its `-link` module.
- **No daemon polls.** A daemon parks on its mailbox until something has work for it (the runtime's Q17), so a step
  is called only after a wake or a timer message.
- **What crosses a link is an intrabuf record with a declared compatibility mode** (architecture.md §13). Everything
  else a daemon takes, such as the `Shard` and the `FileIO`, is `@Local`.

---

## 4. Decisions for this slice

**Ruled as recommended** (the author, 2026-11-30): each row's right-hand column is now the decision. R-6's frame
value was measured in W2: **100 µs** (the W2 notes in §10 give the numbers).

| | Question | Decision |
|---|---|---|
| **R-1** | The runtime's R6 asks for *"a three-node cluster on loopback, three replica runtimes and a gateway"* passing *"the engine's first replication test"*. Replication is M8, after the MVP. | **Split R6.** Slice R is R6's first half: the shard on daemons, spawned in-JVM and as a child process, native. The cluster test moves to M8 and becomes R6's second half. The runtime's plan records the split (clean-slate.md, R6). |
| **R-2** | How code that uses the `Engine` reaches it before there is a wire protocol. | **Inside the shard-replica runtime, as a `@Local` value.** The engine is a provided value of that runtime. A daemon in the same runtime may take it, and the acceptance workload is such a daemon. Nothing outside the runtime reaches it until M7's client, so no handle to it escapes its runtime. *Rejected:* handing the in-JVM child's `Engine` back to whatever spawned it. That would make the in-JVM placement behave differently from a child process, which Q7 and §2.5 of the runtime's plan rule out. |
| **R-3** | One binary or one per runtime kind (the runtime's Q13). | **One binary**, holding the server and shard-replica runtimes and dispatched by `--runtime`. A child process is the same binary run again, as in the runtime's `-acceptance-spawn`. |
| **R-4** | Whether the four steps become four daemons sharing the `Shard`, or one daemon calling all four. | **Four daemons sharing the `Shard`** as a `@Local` value. The `Shard` is already safe for four threads, because `LocalDriver` runs it that way. Compaction cannot then hold up a commit. One thread per daemon costs nothing while it is parked (the runtime's Q17). Splitting a shard into daemons that share nothing is M8's job, when Raft divides the log writer from the version store. |
| **R-5** | How a step's work reaches its daemon (§6.1). | **A wake signal in `-txn`.** The work is queued where it is today. The queueing call also tells a `Wakeup`, which is a JDK-only interface the library declares and a driver supplies. The runtime's `Wakeup` publishes a `@Local` state record per step. Being a state, a burst of wakes collapses into the latest one, so the mailbox never fills. |
| **R-6** | Pacing (the runtime's Q20): a headless daemon's default frame is 30 Hz, so a commit arriving while the sequencer is busy would wait up to 33 ms. | **The sequencer declares a short frame on its `@Daemon`.** The other three keep the default. A step called on a wake runs once. If it reports more work, the daemon wakes itself again for its next frame instead of looping, so no step holds its thread for longer than one step. The frame value comes out of the latency measurement (§1, item 4), measured first in W2. |
| **R-7** | What wakes the compactor when nothing is written. Its horizon moves with time, not with writes. | **The runtime's `Timer`**, which every part may take: a `@Local` compaction tick every `knowledge.compact.every` (default 10 s, matching X). Flushes wake it too. |
| **R-8** | Where the shard is opened and closed. architecture.md §11.0 says its *started* hook opens and replays the log, and *stopping* flushes. | **A provider that closes, not hooks.** A `@Provides @Local Shard` recipe opens and recovers the shard before any daemon is built. A failed recovery is then a failed start (status 70, and a child process the parent sees fail). The runtime closes the shard after every daemon has stopped. *Started* sends the status. architecture.md §11.0 says so. |
| **R-9** | What crosses the server–shard link. | **One state, `ShardStatus`** (shard name, the opening's recovered-to timestamp, the generator id, and `OPEN` or `CLOSING`), sent up. The server owns nothing the shard reads, and the shard is not marked `spawned`: it runs alone too, which the tests use. |
| **R-10** | Settings. | **`knowledge.dir`, `knowledge.maxOffset`, `knowledge.retention`, `knowledge.compact.every`**, plus `StoreConfig` and `SequencerConfig` under `knowledge.store.*` and `knowledge.sequencer.*`, each with today's default. A server passes the ones the shard declares to its child, as the runtime's child settings do. |

---

## 5. What the runtime does not have yet

Found while drafting this slice, and G5 to G7 while building it. None blocks it. G2 is recorded in the runtime's plan as its Q22; G4 is its Q9.

| | Gap | For slice R |
|---|---|---|
| **G1** | **A daemon's long step.** A merge in the compactor can run for seconds, so the watchdog's default `busy` would report it. | The compactor sets `busy` on its `@Daemon`, and its step is bounded by `StoreConfig` as today. Nothing to build. |
| **G2** | **A spawn count chosen at launch.** `@Spawn` is fixed at compile time, but architecture.md §11.0 has "eight shard replicas" as eight runtimes on one machine. | One shard per server. **Ruled** (the runtime's Q22, 2026-11-30), **built** 2026-12-05: `@Spawn(count = n)`, set at launch by `spawn.<name>.count`; instances `<name>-0` to `<name>-<n-1>`, each given its own settings by placeholder (`--knowledge.dir=data/{instance}`); a state carried up from them keyed, so `ShardStatus` is keyed by instance when M9 counts shards. |
| **G3** | **The engine needs the runtime installed locally.** The runtime and atchung are unpushed snapshots: the runtime's link depends on elektro-Q's fix in atchung `eab9c31`. | W0 builds both with `mvn install` before the engine takes a dependency on them, as CLAUDE.md says for cross-repo work. |
| **G4** | **One library of parts, two entries** (the runtime's Q9, still open). `knowledge-shard-runtime` has no entry, and the shard replica's and the acceptance binary's runtimes each list its starter. | This slice is the first real use of Q9's shape, and confirms it or finds what is wrong with it. W2 found G5 and G6. |
| **G5** | **A state topic from a library read as an edge** (found in W2). The processor read a topic's kind only from its initializer, which a class file does not keep, so `Wake`'s key filters were refused in the runtime that lists the starter. | **Fixed in the runtime** (the author, 2026-12-05: fix it there, not around it): `@TopicKind(KEYED_STATE)` on the topic constant, read from the class file and checked against the initializer where the source is seen. |
| **G6** | **A daemon's key filter generated to nothing** (found in W2). `@Subscribe(key = ...)` on a daemon passed the checks, but the wiring subscribed every key, and atchung's `Pump` had no key filter, so every step daemon heard every step's wakes. | **Fixed in atchung and the runtime**, as G5: `Pump.subscribe(..., keys)` never queues another key, so it never wakes the daemon; `Daemons.mailbox(..., stop, keys)` and the generator pass a daemon's keys. |
| **G7** | **One runtime entry per compilation** (found in W4). The runtime's processor compiles one entry per compilation, and a child's before its parent's, so the server and shard-replica entries could not share `knowledge-server` as W0 had them. | **A module for the shard-replica entry**, `knowledge-shard-replica`, as the runtime's own spawn acceptance keeps the child in a module of its own. `knowledge-server` depends on it: one binary still (R-3), and `knowledge-shard-runtime` still has no entry (G4). This answers part of the runtime's Q9: an application of several runtimes needs one module per entry. |

This slice raises neither of the runtime's Q18 (quiescence over daemons) nor Q19 (snapshot reads across daemons).
Its daemons share one `Shard`, and its snapshots are the shard's own. Both arrive with M8 and M9.

---

## 6. Design, by component

### 6.1 The wake signal (`knowledge-txn`, `knowledge-storage`)

- `Wakeup` is one method, `wake(String step)`, declared in `-txn`. `Shard.open` takes one, and the existing overloads
  pass a no-op.
- Each place that queues work for a step calls it after queueing:
  - **sequencer:** a commit handed in;
  - **flusher:** a memtable frozen;
  - **compactor:** a segment written;
  - **builder:** an index build registered.
- A wake that comes too early does no harm, because the step answers *no work*. A missed wake would strand work, so a
  test calls every queueing path with a recording `Wakeup` and checks each one wakes.
- `LocalDriver` is unchanged: it polls, so it may ignore wakes. It can later park on them, which slice R does not
  need.

### 6.2 The step daemons (`knowledge-shard-runtime`)

- One `@Daemon` per step: `Sequencer`, `Flusher`, `Compactor` and `Builder`. Each takes the `@Local Shard`, picks its
  step out of `steps()` by name, and hears a `@Local` state topic of `Wake` records keyed by step name.
- On a wake, the daemon calls the step once. If the step reports more work, it sends itself another wake, which the
  frame gap turns into the next frame's batch (R-6).
- A step that throws stops the runtime with the runtime's fault handling, as a lane does. For a child process the
  parent then sees an exit, and restarts it if allowed. That is today's `LocalDriver` behaviour ("the first failure
  stops every step"), now with a supervisor.
- The `Wakeup` given to `Shard.open` publishes those wakes through a sender. It is safe from any thread: a commit
  arrives from whatever thread calls it.

### 6.3 The shard-replica runtime

- `@VexelRuntime(name = "shard", starters = ShardStarter.class)`, where `ShardStarter` provides the `Shard`, the
  `Engine` over it, the `Wakeup`, the settings and `All<IndexPlugin>` (with `BTreeIndex.PLUGIN`, and slice 3's
  adjacency, if it has its own plugin by then).
- `ShardEngine` stays for the drivers. On the runtime, the `Engine` is a `ShardEngine` built over the provided
  `Shard` with no driver, so it gets a constructor that takes an open `Shard`.

### 6.4 The server runtime (`knowledge-server`)

- `@VexelRuntime(name = "server")` with `@Spawn(runtime = ShardReplica.class, name = "shard", in = CHILD_PROCESS,
  over = UDS, restarts = 3)`. The placement is overridable by `spawn.shard.in=same`.
- A `Supervisor` daemon hears `ShardStatus` and the link's state, and logs both. A lost shard that has used up its
  restarts stops the server with the runtime's `required` rule.

### 6.5 The acceptance binary

- Its `Workload` and `EntityWorkload` become daemons of a runtime of their own. That runtime lists `ShardStarter` and
  the workload, and an acceptance server spawns it, so the kill test (§1, item 6) kills a child the server restarts.
- The binary stops depending on `knowledge-testkit`. Today it uses `LocalDriver` in main code, which only the testkit
  should.
- The workload still prints `acked <n>`, and the child's output reaches the test through the parent, prefixed
  `[shard]`.

---

## 7. Modules

| Module | Changes |
|---|---|
| `knowledge-txn` | `Wakeup`; `Shard.open` takes one; the four queueing paths wake |
| `knowledge-storage` | The flusher's and compactor's queueing paths wake (through the `Wakeup` `Shard` hands down) |
| `knowledge-shard` | `ShardEngine` over an open `Shard`, without a driver |
| `knowledge-index` | `IndexPlugin`s reach `Shard` as a list instead of being named in its code |
| **`knowledge-shard-runtime`** (new) | The step daemons, `ShardStarter`, `Wake`, `ShardStatus`, settings |
| **`knowledge-server`** (new) | The server entry, its `@Spawn`, `Supervisor`; the shard-replica entry (R-3, G4); the native binary |
| `knowledge-acceptance` | The workloads as daemons and their runtime's entry; no `knowledge-testkit` in main code |
| **`knowledge-workload`** (new, W5) | The acceptance server, which spawns the workload's runtime; the native binary |
| `knowledge-architecture` | The guards of §9 |

---

## 8. Tests

- **Unit, deterministic:** each queueing path wakes (§6.1). A step daemon calls its step once per wake and re-wakes
  itself while the step reports work. Idle means no step calls (§1, item 2).
- **The suites again:** the engine, entity, index, query, anomaly and integrity suites. Each is parameterised over a
  `LocalDriver` shard and a runtime-hosted one through `Runtimes`, without copying them.
- **Latency:** a lone commit and a commit storm, on each host, with the numbers recorded in this plan at W2 (§1, item 4).
- **Spawn:** the server with the shard in-JVM and as a child; the shard's status reaches the server; a recovery that
  fails is a failed start, seen by the parent.
- **Native:** §1, items 5 and 6, in `knowledge-workload` (W5) with `-Pnative`.

---

## 9. Architecture guards (`knowledge-architecture`)

1. **Slice 1's rule 4 changes, as slice 1 §9 said it would.** Only `knowledge-shard-runtime`, `knowledge-shard-replica` (W4),
   `knowledge-server`, `knowledge-acceptance` and `knowledge-workload` (W5) reference `dev.vexelray.runtime`.
2. **No engine module references `sibarum.elektroq`.** The links belong to the runtime.
3. **No main code outside `knowledge-testkit` references `knowledge-testkit`.** This catches the acceptance binary's
   `LocalDriver` today.
4. **"Libraries own no threads" stays,** and now names the daemon modules as the place threads come from, by the
   runtime, never by constructing one.

Each is shown red on a planted violation, as before.

---

## 10. Work order

Each step ends with `mvn verify` green and a commit on `develop`. Slice R starts **after slice 3**, since W1 touches
`Shard` and the catalog work of slice 3 is in progress there.

| Step | What | Shown by |
|---|---|---|
| **W0** | `mvn install` atchung and the runtime; the new modules, empty, depending on the runtime; guards 1–3; `vexelray-build-maven-plugin`'s `identify` and `isolate` in the root pom, as every sibling (the runtime's Q6, ruled 2026-11-30: optional, and adopted here) | The bar; each guard red on a planted violation; the shard-replica runtime's `--version` names its source |
| **W1** | The wake signal (§6.1); `ShardEngine` over an open `Shard`; the index plugins as a list | Every queueing path wakes; the slice 1–3 suites unchanged |
| **W2** | The step daemons and `ShardStarter`; the shard-replica runtime on its own | Idle calls nothing; the latency numbers, which set R-6's frame |
| **W3** | The suites through `Runtimes` | §1, item 3 |
| **W4** | The server runtime; `ShardStatus`; the placement setting | Status reaches the server both ways round; a failed recovery is a failed start |
| **W5** | The acceptance binary on daemons, native; the kill test through a restart | §1, items 5 and 6 |
| **W6** | architecture.md and the runtime's plan say what was built, with the measured frame and latency | The docs say what was built |

**Since this plan was written, slice 4 added a fifth step:** the vector step (`VectorIndexes`, slice 4 plan §7.6),
which keeps the HNSW indexes current and checkpoints them. Wherever this plan says four steps or four daemons, read
five: W1 gives the vector step's queueing path a wake too (a commit's vector changes fed to the pending lists), and
W2 gives it a daemon. Like the compactor, its work can run long (a whole build or rebuild in one call, slice 4 plan
§13), so it sets `busy` (G1).

As built in W0 (2026-12-04):

- **The stack installed locally:** atchung (`eab9c31`) and the runtime (`3e4eb3d`), each with `mvn install` on
  `develop`. The root pom names them by property (`vexelray.runtime.version`, `atchung.version`,
  `intrabuf.version`) and manages the runtime's `-api`, `-core`, `-host`, `-link` and `-testing`.
- **`vexelray-build-maven-plugin`** 0.2.1-SNAPSHOT runs `identify` and `isolate` on every module from the root
  pom. `isolate` finds nothing to move: the engine has no platform-specific line.
- **`knowledge-shard-runtime`** holds `ShardStarter`, an empty `@Configuration`, in package
  `dev.vexelray.knowledge.runtime` (the module's last name part, as for every module).
- **`knowledge-server`** holds `ShardReplica`, `@VexelRuntime(name = "shard", starters = ShardStarter.class)`.
  This plan's §7 put the shard-replica entry in `knowledge-shard-runtime`, but §2 and G4 say that module has no entry,
  and R-3 makes server and shard replica one binary, so the entry is here. The runtime's processor writes
  `ShardReplicaWiring`. `ShardReplicaTest` runs it with `--version`: the first line is `knowledge-server` at its
  stamped source, and the stack lists `knowledge-shard` at its own, `knowledge-shard-runtime` and the runtime's core.
- **Guards** (`GuardsTest`, §9):
  - Rule 1: guard 4 now lets `knowledge-shard-runtime`, `knowledge-server` and `knowledge-acceptance` name
    `dev.vexelray.runtime`. Every module is still refused the GUI and the framework.
  - Rule 2: no module names `sibarum.elektroq`.
  - Rule 3: no main code outside `knowledge-testkit` names it, with `knowledge-acceptance` excepted by name
    (`TESTKIT_UNTIL_W5`) until W5 takes it off `LocalDriver`.
  - Rule 4 holds by guard 3, which now scans the two new modules. Generated wirings are scanned like every class:
    `ShardReplicaWiring` constructs no thread and reflects on nothing.
  - Each is shown red on a planted string or reference and quiet on look-alikes (`dev.vexelray.runtimes`,
    `sibarum.elektroquant`), and the runtime is shown allowed in exactly the three modules.

As built in W1 (2026-12-04):

- **`Wakeup`** in `-txn`: `wake(String step)`, with `Wakeup.NONE` for drivers that poll. The step names are
  constants on `Step` (`SEQUENCER`, `FLUSHER`, `COMPACTOR`, `BUILDER`, `VECTORS`, and `Step.NAMES` in `steps()`
  order). `Shard.open(io, settings, wakeup)` takes one; `Shard.open(io, settings)` passes `NONE`. `knowledge-storage`
  knows no step names: `VersionStore.wakeups(frozen, segment)` takes two `Runnable`s, which the shard maps to names.
- **The paths that wake**, each after queueing:
  - **sequencer:** a commit handed in (`Sequencer.submit`, which every commit, DDL, registration and build finish
    goes through); a backfill batch queued (`Sequencer.backfill`); and an allocation that finds the ID reservation
    due for renewal (`IdGenerator.renewal`). A reservation runs low with time, not with work, but it matters only to
    an allocation, so the allocation tells.
  - **flusher:** a memtable frozen (`VersionStore.freeze`, also from `apply`).
  - **compactor:** a flush that wrote a segment.
  - **builder:** a commit that writes `$table` (it may register a build), and a read the builder was refused at its
    clock; both wake it *after the publish*, once reads at the commit are let through
    (`Sequencer.wakeups(queued, published)`). A wake at the applied listener would be too early: the builder would be
    refused the read and never woken again. Also its pending backfill or finishing commit completing
    (`whenComplete`).
  - **vectors:** a commit's vector changes fed, or a catalog write fed, again after the publish.
  - **every step, once, as the shard opens:** what recovery left (frozen memtables, segments to merge, builds to
    resume, the vector feed to catch up) was queued before anyone could be told.
- **A race found and closed:** the vector step's `refresh` reads the catalog at the applied watermark, but the feed
  marked the catalog changed from the applied listener, which runs before the watermark moves. A refresh in between
  missed a new space and cleared the mark, under `LocalDriver` too. The mark is now set after the publish
  (`VectorIndexes.published`).
- **Not woken by work, so for W2's timer (R-7):** the compactor's horizon moving with time, and the vector step's
  checkpoint by age (`CheckpointPolicy.micros`) and rebuild below the horizon. None strands a commit; each waits for
  the next write until the timer exists.
- **`ShardEngine(Shard)`:** an engine over a shard opened, driven and closed by something else; closing it leaves
  the shard open. `ShardEngine.open` passes its driver's `Driver.wakeup()` (default `NONE`) to `Shard.open`.
  `Shard.settings()` is public for it.
- **The index plugins as a list:** `IndexPlugins` in `knowledge-index`, as `VectorIndexPlugins`: `builtIn()` is the
  B-tree, `of(List)` refuses two of one kind. `ShardSettings` carries it (`indexes`, `withIndexes(List)`), which the
  runtime's `All<IndexPlugin>` will fill. An index definition names no kind yet, so each index is of
  `IndexPlugins.DEFAULT_KIND` (`btree`); a shard without it refuses tables with indexes.
- **Shown by** `WakeTest`:
  - Each path with a recording wakeup and `ManualDriver`, over a `ShardEngine(Shard)`. A plant removing any one of
    the nine wakes above fails it.
  - A workload over all five steps (registration, an embedding with HNSW, enough rows to flush and compact, an online
    index and check, vector churn), then a restart, on the testkit's new `WakeDriver`, which steps only on wakes and
    rewakes a step that reports more work, as the daemons will (R-6). It finishes; the indexes equal the rows; an idle
    shard calls no step for 200 ms. With the builder's future wake planted out, the online build stalls until its
    30 s timeout; with the vector wake out, the graphs fall behind the rows.
  - The slice 1–4 suites run unchanged on `LocalDriver`, which ignores wakes.

As built in W2 (2026-12-05):

- **The step daemons** in `knowledge-shard-runtime`: `SequencerDaemon`, `FlusherDaemon`, `CompactorDaemon`,
  `BuilderDaemon` and `VectorsDaemon`, named after their steps (`vexel-daemon-sequencer` and so on), on a shared
  `StepDaemon`. Each takes the `@Local Shard`, picks its step by name, and hears `Wake` filtered to its own key. A wake
  calls the step once; a step that reports more work sends its own wake, which its frame turns into the next frame's
  call (R-6). Each also calls its step once as it starts: the shard wakes every step as it opens, but it opens in a
  provider, before any mailbox exists, and a wake nobody hears is dropped. A step that throws throws out of the
  delivery, which the runtime's fault policy handles.
- **`Wake`**: `@IntrabufMessage(name = "knowledge.Wake")`, its topic `@Local` and a state keyed by step, marked
  `@TopicKind(KEYED_STATE)` (G5). `knowledge-shard-runtime` runs the runtime's and intrabuf's processors.
- **The timer (R-7)**: `CompactorDaemon` and `VectorsDaemon` take the runtime's `@Local Timer` and send their own wake
  every `knowledge.compact.every` and `knowledge.vectors.every` (both `10s`), from `started` to `stopping`. The
  vector step's tick is for its checkpoint by age. Both declare `stall` and `busy` of `5m` (G1): a merge or a whole
  HNSW build runs in one call.
- **The sequencer's frame (R-6): 100 µs**, measured by `CommitLatencyTest` on Windows. It holds a `LocalDriver`
  shard and the shard-replica runtime open at once, with default settings on real directories, so every commit
  forces the log. It measures them in three alternating rounds, so a stall of the shared disk lands on both: a lone
  commit's latency pooled over 3,000 commits, and a 16-thread storm's best round. Four runs at 100 µs:

  | | Lone commit, median | Storm |
  |---|---|---|
  | `LocalDriver` | 1.87–1.90 ms | 8,496–10,215 commits/s |
  | Daemons, 100 µs | 1.87–1.96 ms (at most +0.08 ms) | 9,406–10,239 commits/s (92–120%) |
  | Daemons, 1 ms (two runs) | 2.10–2.26 ms (+0.13 to +0.32 ms) | 73% and 93% |

  At 1 ms every forced batch is followed by a millisecond with nothing taken, which a storm feels. Back to back is
  not open to it: a daemon that wakes itself is a loop, and the runtime refuses it unpaced (Q20). Run one host after
  the other, the storm varied by a factor of two between runs, so the alternation is what makes §1 item 4's 10% a
  fair test. The test asserts both bounds.
- **`ShardStarter`** provides `IndexPlugin` (the B-tree), `Wakeup` (a sender of `Wake`, safe from any thread), the
  `ShardSettings`, the `Shard` (opened in `knowledge.dir`, a failure thrown out of its recipe) and the `Engine`, a
  `ShardEngine` over the shard. It lists the five daemons. `All<IndexPlugin>` fills `ShardSettings.indexes`. The
  runtime closes the shard after the daemons have stopped.
- **Settings (R-10)**, each with the engine's default: `knowledge.dir` (`data`), `knowledge.maxOffset` (`500ms`),
  `knowledge.retention` (`5m`), `knowledge.generator` (`1`), `knowledge.compact.every`, `knowledge.vectors.every`;
  `knowledge.store.memtableBytes`, `.blockBytes`, `.compactionWidth`, `.sizeRatio`, `.maxSegments` and
  `.logSegmentBytes`; `knowledge.sequencer.deadline` (`10s`) and `.maxBatch` (`1000`). Durations are spelled as the
  runtime spells a frame (`Durations`).
- **Found and fixed on the way:** G5 and G6 (§5), in the runtime (`@TopicKind`, the daemon's keys through
  `Daemons.mailbox` and the generator; `25cdb0b`) and in atchung (`Pump.subscribe` with keys; `3c4fdb0`), each
  committed on `develop` and installed again before the engine built on them.
- **Shown by**, in `knowledge-server`, running the shard-replica runtime in the test's JVM (`Hosted`, a spawned
  headless host, its parts read through `ShardReplicaWiring`):
  - `StepDaemonsTest`: each step called once as its daemon starts. Then a workload (2,000 rows, flushes and
    compactions on small memtables, an online index build) committed on wakes alone. Then ten idle seconds call no
    step (§1 item 2). Then an orderly close, status 0, and a restart that has every row and index entry. With the
    rewake planted out, the online build stalls until it times out.
  - The timer, at 50 ms, calls the compactor at least five times a second and no other step. This test caught G6:
    each tick had called every step.
  - `CommitLatencyTest`: §1 item 4, as above.
  - `DurationsTest` in `knowledge-shard-runtime`.
- **Not yet:** `ShardStatus` and the server (W4); the suites through `Runtimes` (W3); the acceptance binary and native
  (W5). The shard-replica runtime runs standalone and answers `--version` as at W0.

As built in W3 (2026-12-05):

- **One set of suites, two hosts.** The suites open their engine through `Hosts.open(io, settings, driver)` in the
  testkit's test sources, in place of `ShardEngine.open`; nothing else in them changed. With no host registered it is
  `ShardEngine.open` on the suite's `LocalDriver`, as before. `knowledge-testkit` now builds a test jar, and
  `knowledge-server` runs it a second time (surefire execution `suites-on-daemons`, `dependenciesToScan`) with
  `DaemonHost` registered as the testkit's `Hosts.Host` service. The suite's driver is then never started.
- **`DaemonHost`** launches, for each engine a suite opens, a `SuiteShard` runtime through the runtime's `Runtimes`.
  That runtime lists `ShardStarter` and a test `SuiteStarter`, which provides the suite's `FileIO` (its in-memory
  `FaultyFileIO`) and its `ShardSettings`, handed over in the JVM under a key the runtime is launched with. Everything
  else, the daemons, wakes, timer, and the shard opened in a provider and closed after the daemons, is the
  production code. Closing the engine stops the runtime. It fails the test if a step failed on its daemon
  (`StepDaemon.failure()`, new, as `LocalDriver.failure()`) or the runtime closed with a status other than 0.
- **What that needed in main code:**
  - `ShardStarter.files` provides the `FileIO` (`knowledge.dir`, a `DirectoryFileIO`), and `ShardStarter.settings`
    is now `@Default`, so a runtime replaces them by providing its own. `ShardStarter.shard` takes the `FileIO`.
  - `ShardEngine(Shard, AutoCloseable owner)`: an engine whose close closes the owner, here the runtime.
  - `VectorIndexes.saved()`, below.
- **The suites on daemons:** `AnomalyTest`, `BuildTest`, `EdgeTest`, `EmbeddingTest`, `EngineTest`, `EntityTest`,
  `GraphFuzzTest`, `GraphTest`, `HierarchyTest`, `HistoryTest`, `HopTest`, `IndexTest`, `IntegrityTest`,
  `QueryFuzzTest`, `QueryTest`, `ReachTest`, `RegistrationTest`, `TypedTraversalTest`, `VectorFuzzTest`,
  `VectorIndexPluginTest`, `VectorQueryTest` and `VectorTest`: 104 tests, with the history checkers finding no
  anomaly. The crash suites (`EngineCrashTest`, `EntityCrashTest`, `VectorCrashTest`) and the step-by-step ones
  (`WakeTest`, `HnswTest`, `VectorFileTest`) step a `ManualDriver` by hand, and stay on the testkit only. So do the
  parts of `BuildTest` and `VectorTest` that do the same.
- **One suite assumed a polling driver.** `VectorFuzzTest.churnOldSnapshotsAndRestarts` restarts the shard and
  expects both vector indexes loaded from their files. A vector index is written to its file on the step call after
  its build. `LocalDriver` makes that call at once, but a daemon makes it a frame later, so a restart inside that
  frame found one index with no file and built it again (2 runs in 6). Building again is correct; the test's
  expectation was not safe on any driver. The test now waits for `VectorIndexes.saved()` before it restarts: every
  index ready, and none still owed the file write that follows a build. It then passed 8 runs in 8. Its
  `hold("vectors", …)` does nothing on daemons, and it still saw every case it counts, the graph's tail included.
- **Shown by:**
  - `DaemonHostTest`: in `knowledge-server` the host is `DaemonHost`. A commit through it completes with a
    `ManualDriver` that nobody steps, and a reopen recovers it.
  - With the daemon's rewake planted out, `BuildTest` on daemons fails 6 of its 7 tests.
  - The suites still pass on `LocalDriver` in the testkit.

As built in W4 (2026-12-05):

- **`ShardStatus`** in `knowledge-shard-runtime`: `@IntrabufMessage(name = "knowledge.ShardStatus", compat = FULL)`,
  holding the shard's name, what the opening recovered to (`Shard.recoveredTo()`, new: the applied watermark as the
  shard opened), the generator id, and `OPEN` or `CLOSING` (R-9). A state keyed by shard name, so M9's counted shards
  each keep their own, marked `@TopicKind(KEYED_STATE)` (G5). `StatusDaemon`, listed by `ShardStarter`, sends `OPEN`
  as the runtime starts, after the shard has recovered in its provider and every daemon is built, and `CLOSING` as it
  stops (R-8). The name is the setting `knowledge.shard` (`shard`). In a shard-replica runtime run alone, nothing
  hears it.
- **The server runtime** in `knowledge-server`: `Server`, `@VexelRuntime(name = "server")` with
  `@Spawn(runtime = ShardReplica.class, name = "shard", in = CHILD_PROCESS, over = UDS, restarts = 3)`, required.
  `--spawn.shard.in=same` moves the shard into the server's JVM. Its `ServerStarter` lists the `Supervisor`, a daemon
  that hears `ShardStatus` and `LinkState` and prints each. The processor finds what the link carries: nothing down,
  `ShardStatus` up. The shard's settings given to the server (`--knowledge.dir` and the rest) reach the shard, which
  declares them.
- **The shard-replica entry moved to a module of its own, `knowledge-shard-replica`** (G7 below), with the tests
  that run that runtime alone: `ShardReplicaTest`, `StepDaemonsTest`, `CommitLatencyTest` and their `Hosted`.
  `knowledge-server` depends on it, so the two runtimes are still one binary (R-3), and a child process is `Server`
  run again with `--runtime=shard`. §9's rule 1 now names four modules that know the runtime:
  `knowledge-shard-runtime`, `knowledge-shard-replica`, `knowledge-server` and `knowledge-acceptance`.
- **Found and fixed on the way:** G5 again, in the runtime's own `LinkState`, which a daemon outside the runtime was
  refused as an edge. Now marked `@TopicKind(KEYED_STATE)` in the runtime (`fc2d5fd` on `develop`, installed with
  the runtime's Q22 before the engine built on it), as ruled for G5.
- **Shown by** `ServerTest`, through `Runtimes`, each case with the shard in the server's JVM and as a child process:
  - A shard with a committed row is prepared on `LocalDriver`. The server is launched with `--knowledge.dir` at it,
    and hears `OPEN` from `shard`, generator 1, recovered to at least that row's commit timestamp. The link was
    `connected`, and the server closes in order with status 0.
  - The shard's log has its header damaged. The shard's recovery fails in its provider (`LogCorruptedException`),
    which fails its start and so the server's: status 70 in both placements (R-8), and no status heard.
- **A suite's floor met by timing.** `IntegrityTest` needs more than ten of each outcome from its four writers, and
  how many conflicts they meet depends on how their commits interleave. On daemons a run met 9 (once in four full
  runs). Its writers now go on past their 250 transactions, up to 2,500, until every outcome has been seen more than
  ten times; then 6 runs in 6 on daemons, and on `LocalDriver`. The integrity checks themselves never failed.
- **Not yet:** a child killed and restarted (W5, §1 item 6).

As built in W5 (2026-12-05):

- **The workloads on daemons** (`knowledge-acceptance`). The entity, graph and vector workloads and the kill test's
  writer take an `Engine` instead of opening a `ShardEngine` on `LocalDriver`; `knowledge-testkit` is gone from main
  code, and §9's rule 3 no longer excepts anything (`TESTKIT_UNTIL_W5` removed). `WorkloadDaemon` runs a part's phase
  and sends a `WorkloadResult` state up. The kill test's writer re-sends itself a local `Go` after each batch and
  prints `acked <n>`, so it never holds its frame. `WorkloadShard`, `@VexelRuntime(name = "shard")`, lists
  `ShardStarter` and `WorkloadStarter`, whose `@Provides ShardSettings` overrides `ShardStarter`'s `@Default`.
- **The acceptance server in a module of its own, `knowledge-workload`** (G7 again: one runtime entry per
  compilation). `WorkloadServer`, `@VexelRuntime(name = "acceptance")`, spawns `WorkloadShard` as `shard`: a child
  process over UDS with three restarts, or in its JVM with `--spawn.shard.in=same`. It lists the server's
  `ServerStarter`, so the `Supervisor` prints the shard's status and the link's state, and a `Conductor` that hears
  the `WorkloadResult`, prints `ok <part> <phase> <found>` and stops the host with status 0, or prints the failure
  and stops with status 1.
- **Phases instead of in-process reopenings.** Each part's restarts are now runs of the binary. A part (`things`,
  `entities`, `vectors`) runs in three phases, each a launch on the store the last one left. The slice 1 to 4
  workloads' checks are unchanged.
- **The kill test drives the runtime** (§1 item 6). `--workload.part=kill --workload.phase=write` runs the writer in
  the child. The test reads `[shard] acked <n>` relayed by the server. It kills the child's process three times
  mid-workload. Each time the server reports the link lost, restarts the shard, and hears its `OPEN` again, and the
  acks resume above the last. Then the whole tree is killed, and `--workload.phase=verify` finds at least every
  acknowledged row, in whole commits. A killed shard's last acks can arrive after the kill, since the child's output
  and the server's own lines take different paths, so a round counts acks only after its `OPEN`.
- **Found and fixed on the way:** `knowledge-processor`'s `EntityProcessor` claimed every annotation (`*` and
  `return true`). In a module that also runs the runtime's and intrabuf's processors, they then saw nothing: no
  wiring, no codecs. It now claims nothing.
- **Shown by** `WorkloadTest` on the JVM program and `WorkloadNativeTest` on the binary from `mvn -Pnative verify`
  (empty reachability config): every part's three phases with the shard in the server's process and as a child, and
  the kill test with three restarts. The JVM kill test passed 4 runs out of 4.

As built in W6 (2026-12-06), the docs:

- **architecture.md:**
  - §11.0 has *As built in slice R*: the step daemons and their wakes, the 100 µs frame with the measured latency, the
    shard opened in a provider, the one binary, and what showed it.
  - §10's registry is `All<IndexPlugin>`, built.
  - §14 places the new modules: `knowledge-shard-runtime`, `knowledge-shard-replica` and `knowledge-acceptance` with
    the daemons; `knowledge-server` and `knowledge-workload` with the deployables. Each runtime entry is in a module of
    its own.
  - §15 marks slice R done.
  - §17 Q10 has the runtime's Q22 built.
- **The runtime's clean-slate.md:**
  - Its status and §4.0 have R6a built.
  - R6 has *R6a as built*: the measured pacing, the spawn and kill, `Runtimes` as a test host, G5 and G6 fixed there,
    and the processor that claimed `*`.
  - §2.7 notes that the shard replica's daemons are the steps, not a split of storage and transactions, which is M8.
  - Q9 has slice R's evidence for ruling. Q9 stays open: it is the author's to close.
- **README** has slice R done, with a paragraph on it. **CLAUDE.md** has the runtime as a dependency.
- §1's six items are each shown by the tests recorded at W2 to W5. Nothing but docs changed in W6, so W5's green
  `mvn verify` and `mvn -Pnative verify` stand.

---

## 11. Risks

- **Pacing costs latency.** The frame gap is right for most daemons and wrong for a group-commit sequencer. If one
  short frame does not bring the sequencer within §1's bound, the fallback is the `@Daemon` opt-out to back-to-back
  batches, which Q20 allows when written down. W2 measures before anything else is built on it.
- **Wakes missed under a race.** A step that decides *no work* just as work is queued, then parks, strands it. The
  wake is sent after the queueing, and a wake that finds no work costs one step call, so a wake can arrive early but
  is never lost. The concurrency tests run with a step delayed between its check and its return to look for it.
- **Restart and the log.** A child killed between the log's force and its acknowledgement restarts with a commit the
  workload never saw acknowledged. That is allowed, and is what slice 1's kill test already checks: every
  acknowledged row is present, and rows are whole batches.
- **Windows' `force`** was slice 1's known latency risk. It now sits inside a daemon's batch, which could hide it in
  the frame. The latency numbers are taken on Windows first.

---

## 12. After this slice

M7's wire protocol and client come next. With them, an application talks to a shard-replica runtime over a link,
in-JVM or not, and `knowledge-embedded` becomes that client over the in-VM transport. R6's second half, the cluster
and its replication test, waits for M8.
