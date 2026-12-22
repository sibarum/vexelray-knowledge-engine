import Mathlib

/-!
# Knowledge engine: the single-node commit protocol

vexelray-knowledge-engine is an MVCC store. A write creates a version stamped with its transaction's commit
timestamp, and a reader at snapshot `S` sees the versions at or below `S`. On one node a single writer, the
**sequencer**, decides commits in batches (architecture.md §6, slice-1 §7.5). Each step it

1. answers commits whose idempotency key it has already decided with the original outcome, and refuses
   commits past their deadline, `snapshot + X`;
2. sorts the rest by rank: a `COMMIT_PRIORITY` holder first, then the newer snapshot, the earlier proposed
   commit timestamp, a trusted client over an untrusted one, the lower transaction id;
3. validates them in that order: a commit conflicts with any version on a key it writes or guards that was
   committed after its snapshot, including versions accepted earlier in the same batch (guards are slice-2
   §7.4's: keys and ranges a commit relies on without writing them);
4. gives each accepted commit a timestamp above the clock, the trusted client's stamp, and the timestamp cache
   of every key it writes;
5. appends the accepted commits to the log and applies them.

This file is that protocol as computable definitions, so it can also serve as a reference oracle for the
Java tests. `KnowledgeProofs/Safety.lean`, `KnowledgeProofs/Batch.lean` and `KnowledgeProofs/Liveness.lean` prove things about
it, and `KnowledgeProofs/Counterexamples.lean` runs it on the cases where a reading of the design fails.

## Choices the model makes

* Keys and timestamps are natural numbers. An HLC timestamp (wall time, counter) is totally ordered, and
  every proof uses only its order and that a timestamp above any given one exists.
* Steps 3 and 4 interleave per commit: a commit is validated, then stamped, then the next one is validated.
  "Versions accepted earlier in this batch" must have timestamps to be compared with a snapshot, so this is
  the only reading of §7.5 that makes step 3 well-defined.
* Deciding a commit records its idempotency key *at once*, so a duplicate later in the same batch is answered
  like one from an earlier batch. Step 1 as written filters before the sort and would let two copies of one
  commit in one batch both commit.
* The idempotency check comes before the deadline check. The idempotency window (10 min) is far longer than
  `X` (10 s), so a resend after a dropped connection is usually past its deadline, and must still get its
  original outcome.
* Step 5 is a separate transition, `publish`. Between deciding a batch and publishing it (the log force),
  reads may be served. `Config.readsWait` says whether a read waits for the batches in flight; the design
  only says a read at a snapshot above the clock waits for the clock (slice-1 §4).
  `KnowledgeProofs/Counterexamples.lean` shows that this is not enough.
* A read waits only for the batches in flight that write a key it covers (`canServe`): the others cannot change
  what it sees. So a read of one item says nothing of another at the same timestamp: each is served for itself.
  `canRead` is the stronger condition, that a read of anything could be served: it is the applied watermark, which
  feeds and coverage promise.
* `Config.honourPast` is architecture.md §6.2's reading of trusted timestamps: a trusted client's stamp is
  honoured even below the clock, pushed only above the timestamp cache. Slice-1 §7.5 instead puts every
  commit timestamp above the clock. The proofs of log order assume the slice-1 reading, and
  `KnowledgeProofs/Counterexamples.lean` shows what the other one breaks.
* An untrusted commit's proposed timestamp, the "commit timestamp" it is ranked by, is the clock when it
  arrived. The design does not say what an untrusted commit is ranked by before it has a timestamp.
* The timestamp cache is exact: the record of every read served. A bounded cache with a low-water mark
  answers at least as high for every key, which only raises commit timestamps, so the safety results carry
  over to it.
* Several batches may be in flight at once (pipelined group commit). A new batch is validated against the
  log and the batches in flight.

## Claims (slice 6, §6.1)

A priority transaction may outlive the deadline, so it **claims** what it will write and holds what it relies on:
while its claims stand, no other commit writes a key they cover. `claim` grants a transaction's claims, all or
none, and `release` drops them. Choices:

* A commit names the `owner` of its claims. It is exempt from the deadline only while that owner holds a claim:
  a transaction that has committed, or was ended, is an ordinary commit from then on. So the exemption cannot
  outlive the claims that justify it, and a commit resent after the idempotency window is refused as expired.
  The `priority` flag is only the rank, as before.
* Only an accepted commit releases its owner's claims in the same step. One that is refused leaves them for the
  `release` that ends its transaction.
* Granting is an action of its own, between batches. An implementation that decides commits and claims in one
  pass is a sequence of `prepare`s and `claim`s.
* A claim asked for by a transaction that already has its snapshot names it, and is refused if a covered key has a
  newer version. One made as a transaction begins names none, because its snapshot is taken afterwards.
-/

namespace Knowledge

/-- A key. (Notation rather than a definition, so that `omega` sees a natural number.) -/
scoped notation "Key" => ℕ

/-- A timestamp. -/
scoped notation "Ts" => ℕ

/-- What a read covered: one key, or every key from `lo` to `hi`. -/
inductive ReadItem where
  | key (k : Key)
  | range (lo hi : Key)
  deriving DecidableEq, Repr

/-- Whether the read covered key `k`. -/
def ReadItem.covers : ReadItem → Key → Bool
  | .key k', k => k' == k
  | .range lo hi, k => decide (lo ≤ k) && decide (k ≤ hi)

/-- Whether two items cover a common key (`meets_iff`). -/
def ReadItem.meets : ReadItem → ReadItem → Bool
  | .key k, r => r.covers k
  | r, .key k => r.covers k
  | .range lo hi, .range lo' hi' => decide (max lo lo' ≤ min hi hi')

/-- What a claim is for: keys its owner will write, or keys it only relies on. -/
inductive ClaimKind where
  | write
  | hold
  deriving DecidableEq, Repr

/-- A claim: until it is released, only its owner's commit may write a key it covers. -/
structure Claim where
  /-- The priority transaction it belongs to. -/
  owner : ℕ
  item : ReadItem
  kind : ClaimKind
  deriving DecidableEq, Repr

/-- A commit as the sequencer receives it. -/
structure Commit where
  /-- Transaction id: the last tiebreak of the rank. -/
  id : ℕ
  /-- Idempotency key. -/
  idem : ℕ
  /-- The snapshot the transaction read at. -/
  snapshot : Ts
  /-- Proposed commit timestamp: a trusted client's own, otherwise the clock when the commit arrived. -/
  stamp : Ts
  /-- Whether the client holds `TRUSTED_CLOCK`. -/
  trusted : Bool
  /-- Whether the transaction holds `COMMIT_PRIORITY`. -/
  priority : Bool
  /-- The read set. Snapshot isolation validates writes only; the read set is kept for `SERIALIZABLE`. -/
  reads : List ReadItem
  /-- The keys it writes. -/
  writes : List Key
  /-- Its guards (slice-2 §7.4): keys and ranges it does not write but that must not have changed since its
  snapshot. A reference guards the row it names; a delete guards the range of references to it. -/
  guards : List ReadItem := []
  /-- The priority transaction whose claims it commits under, if any (slice 6). -/
  owner : Option ℕ := none
  deriving DecidableEq, Repr

/-- An accepted commit: what the log holds. Each written key gets a version at `ts`. -/
structure Entry where
  id : ℕ
  idem : ℕ
  snapshot : Ts
  ts : Ts
  writes : List Key
  /-- The guards it was validated with. The sequencer never reads them again; the invariants do. -/
  guards : List ReadItem := []
  deriving DecidableEq, Repr

/-- The outcome of a commit. -/
inductive Outcome where
  | committed (ts : Ts)
  | conflict
  | expired
  /-- It writes a key another transaction has claimed. -/
  | claimed
  deriving DecidableEq, Repr

/-- A decided idempotency key: when it was decided, and how. -/
structure Seen where
  idem : ℕ
  time : Ts
  outcome : Outcome
  deriving DecidableEq, Repr

/-- A read the node has served: what it covered, at which timestamp, and the versions it returned. -/
structure Served where
  item : ReadItem
  ts : Ts
  result : List (Key × Ts)
  deriving DecidableEq, Repr

/-- The engine's parameters. -/
structure Config where
  /-- The deadline: a commit must arrive before `snapshot + X`. -/
  X : ℕ
  /-- How long a decided idempotency key is remembered. -/
  W : ℕ
  /-- Honour a trusted client's stamp below the clock (architecture.md §6.2's reading). -/
  honourPast : Bool := false
  /-- A read waits until no batch in flight has a timestamp at or below it. -/
  readsWait : Bool := true
  deriving DecidableEq, Repr

/-- One node's state. -/
structure State where
  /-- The hybrid logical clock. -/
  clock : Ts
  /-- Commits appended and applied, in log order. -/
  log : List Entry
  /-- Commits accepted and stamped but not yet appended: batches waiting for the log force. -/
  inflight : List Entry
  /-- Every read served. This is the timestamp cache. -/
  served : List Served
  /-- Decided idempotency keys, newest first. -/
  seen : List Seen
  /-- The claims granted and not yet released. -/
  claims : List Claim := []
  deriving DecidableEq, Repr

/-- The empty node. -/
def State.init : State := ⟨0, [], [], [], [], []⟩

/-! ## Reads -/

/-- The versions entry `e` makes that a read of `r` at `T` sees. -/
def versions (e : Entry) (r : ReadItem) (T : Ts) : List (Key × Ts) :=
  if e.ts ≤ T then (e.writes.filter r.covers).map (·, e.ts) else []

/-- Every version a read of `r` at `T` sees: those on a covered key with timestamp at most `T`. A reader
takes the newest per key; this is the whole set it chooses from. -/
def visible (log : List Entry) (r : ReadItem) (T : Ts) : List (Key × Ts) :=
  log.flatMap (versions · r T)

/-- The timestamp cache's value for key `k`: the highest read served on it, or `0`. -/
def cacheAt (served : List Served) (k : Key) : Ts :=
  served.foldr (fun sv m => if sv.item.covers k then max sv.ts m else m) 0

/-- One more than the cache's value for every key in `ks`. -/
def cacheFloor (served : List Served) (ks : List Key) : Ts :=
  ks.foldr (fun k m => max (cacheAt served k + 1) m) 0

/-! ## The sequencer -/

/-- Step 4: the commit timestamp. Above the cache of every written key; at or above a trusted client's
stamp; and above the clock, unless `honourPast` honours a trusted stamp below it. -/
def assignTs (cfg : Config) (served : List Served) (clock : Ts) (c : Commit) : Ts :=
  if cfg.honourPast && c.trusted then max (cacheFloor served c.writes) c.stamp
  else max (clock + 1) (max (cacheFloor served c.writes) (if c.trusted then c.stamp else 0))

/-- Whether two write sets share a key. -/
def overlaps (ks ks' : List Key) : Bool := ks.any (fun k => decide (k ∈ ks'))

/-- Whether a guard in `gs` covers a key in `ks`. -/
def guarded (gs : List ReadItem) (ks : List Key) : Bool := ks.any (fun k => gs.any (·.covers k))

/-- Step 3: some version in `vs` committed after `c`'s snapshot is on a key `c` writes or guards. -/
def conflicts (vs : List Entry) (c : Commit) : Bool :=
  vs.any (fun e => decide (c.snapshot < e.ts) && (overlaps e.writes c.writes || guarded c.guards e.writes))

/-- Some claim of another owner covers a key `c` writes. -/
def claimed (cls : List Claim) (c : Commit) : Bool :=
  c.writes.any (fun k => cls.any (fun cl => decide (c.owner ≠ some cl.owner) && cl.item.covers k))

/-- `c`'s owner holds a claim. -/
def holding (cls : List Claim) (c : Commit) : Bool := cls.any (fun cl => decide (c.owner = some cl.owner))

/-- The claims left once `o`'s are released; no owner, no change. -/
def dropOwner (cls : List Claim) (o : Option ℕ) : List Claim := cls.filter (fun cl => decide (o ≠ some cl.owner))

/-- The outcome recorded for idempotency key `k`, if it was decided no more than `W` before `now`. -/
def lookupSeen (cfg : Config) (seen : List Seen) (now : Ts) (k : ℕ) : Option Outcome :=
  (seen.find? (fun e => e.idem == k && decide (now ≤ e.time + cfg.W))).map Seen.outcome

/-- The rank, as a key sorted ascending: priority holders, newer snapshots, earlier stamps, trusted clients
and lower ids first. -/
def rankKey (c : Commit) : Bool ×ₗ ℕᵒᵈ ×ₗ ℕ ×ₗ Bool ×ₗ ℕ :=
  toLex (!c.priority, toLex (OrderDual.toDual c.snapshot, toLex (c.stamp, toLex (!c.trusted, c.id))))

/-- `a` ranks at or before `b`. -/
def Ranked (a b : Commit) : Prop := rankKey a ≤ rankKey b

instance : DecidableRel Ranked := fun a b => inferInstanceAs (Decidable (rankKey a ≤ rankKey b))

/-- Step 2: the batch in rank order. -/
def rankSort (b : List Commit) : List Commit := b.insertionSort Ranked

/-- The sequencer's working state while it walks a sorted batch. -/
structure Acc where
  clock : Ts
  seen : List Seen
  accepted : List Entry
  outcomes : List (Commit × Outcome)
  claims : List Claim

/-- The log entry for `c` committed at `ts`. -/
def Commit.entry (c : Commit) (ts : Ts) : Entry := ⟨c.id, c.idem, c.snapshot, ts, c.writes, c.guards⟩

/-- Steps 1, 3 and 4 for a commit whose key was not seen: deadline (unless its owner holds claims), other owners'
claims, validation against `base` (the log and
batches in flight) and the batch's acceptances so far, then the timestamp. -/
def judge (cfg : Config) (base : List Entry) (served : List Served) (now : Ts) (a : Acc) (c : Commit) :
    Outcome :=
  if c.snapshot + cfg.X ≤ now ∧ holding a.claims c = false then .expired
  else if claimed a.claims c then .claimed
  else if conflicts (base ++ a.accepted) c then .conflict
  else .committed (assignTs cfg served a.clock c)

/-- Record outcome `o` for `c`. An accepted commit releases its owner's claims. -/
def record (now : Ts) (c : Commit) (o : Outcome) (a : Acc) : Acc where
  clock := match o with | .committed ts => max a.clock ts | _ => a.clock
  seen := ⟨c.idem, now, o⟩ :: a.seen
  accepted := match o with | .committed ts => a.accepted ++ [c.entry ts] | _ => a.accepted
  outcomes := a.outcomes ++ [(c, o)]
  claims := match o with | .committed _ => dropOwner a.claims c.owner | _ => a.claims

/-- Decide one commit: a seen key gets its recorded outcome and changes nothing else. -/
def process (cfg : Config) (base : List Entry) (served : List Served) (now : Ts) (a : Acc) (c : Commit) :
    Acc :=
  match lookupSeen cfg a.seen now c.idem with
  | some o => { a with outcomes := a.outcomes ++ [(c, o)] }
  | none => record now c (judge cfg base served now a c) a

/-- Decide a batch: walk it in rank order. -/
def decideBatch (cfg : Config) (s : State) (b : List Commit) : Acc :=
  (rankSort b).foldl (process cfg (s.log ++ s.inflight) s.served s.clock) ⟨s.clock, s.seen, [], [], s.claims⟩

/-- Steps 1–4: decide a batch and hold its accepted commits in flight. Returns each commit's outcome. -/
def prepare (cfg : Config) (s : State) (b : List Commit) : State × List (Commit × Outcome) :=
  let a := decideBatch cfg s b
  ({ s with clock := a.clock, inflight := s.inflight ++ a.accepted, seen := a.seen, claims := a.claims }, a.outcomes)

/-- Step 5: the log force has completed; append and apply everything in flight. -/
def publish (s : State) : State := { s with log := s.log ++ s.inflight, inflight := [] }

/-- One sequencer step with nothing read in between: decide, then publish. -/
def step (cfg : Config) (s : State) (b : List Commit) : State × List (Commit × Outcome) :=
  let p := prepare cfg s b
  (publish p.1, p.2)

/-- Whether a read of anything at `T` may be served now, so `T` is at or below the applied watermark: not above the
clock, and, if reads wait, below every timestamp in flight. -/
def canRead (cfg : Config) (s : State) (T : Ts) : Bool :=
  decide (T ≤ s.clock) && (!cfg.readsWait || s.inflight.all (fun e => decide (T < e.ts)))

/-- Whether a read of `r` at `T` may be served now: not above the clock, and, if reads wait, below the timestamp of
every commit in flight that writes a key it covers. -/
def canServe (cfg : Config) (s : State) (r : ReadItem) (T : Ts) : Bool :=
  decide (T ≤ s.clock) && (!cfg.readsWait || s.inflight.all (fun e => decide (T < e.ts) || !e.writes.any r.covers))

/-- Serve a read of `r` at `T`, recording it in the timestamp cache, or leave it waiting. -/
def serve (cfg : Config) (s : State) (r : ReadItem) (T : Ts) : State :=
  if canServe cfg s r T then { s with served := ⟨r, T, visible s.log r T⟩ :: s.served } else s

/-! ## Claims -/

/-- Two claims that may not stand together: different owners, a common key, and at least one of them to write. -/
def Claim.clash (a b : Claim) : Bool :=
  decide (a.owner ≠ b.owner) && (decide (a.kind = .write) || decide (b.kind = .write)) && a.item.meets b.item

/-- No version in `vs` newer than `S` is on a key `r` covers. -/
def quiet (vs : List Entry) (r : ReadItem) (S : Ts) : Bool :=
  vs.all (fun e => decide (e.ts ≤ S) || !e.writes.any r.covers)

/-- The claims transaction `o` asks for. -/
def claimsOf (o : ℕ) (wants : List (ReadItem × ClaimKind)) : List Claim := wants.map (fun w => ⟨o, w.1, w.2⟩)

/-- Whether the claims `cs` can be granted: none clashes with one that stands and, for a transaction with snapshot
`S`, nothing they cover has changed since. -/
def grantable (s : State) (S : Option Ts) (cs : List Claim) : Bool :=
  cs.all (fun c => s.claims.all (fun d => !c.clash d)) &&
    match S with
    | none => true
    | some S => cs.all (fun c => quiet (s.log ++ s.inflight) c.item S)

/-- Grant the claims `cs`, all or none. -/
def grant (s : State) (S : Option Ts) (cs : List Claim) : State :=
  { s with claims := if grantable s S cs then s.claims ++ cs else s.claims }

/-- Drop `o`'s claims: its transaction has ended. -/
def release (s : State) (o : ℕ) : State := { s with claims := dropOwner s.claims (some o) }

/-! ## Executions -/

/-- What can happen on the node. -/
inductive Action where
  /-- Physical time advances. -/
  | tick (d : ℕ)
  /-- A read at `T` arrives. -/
  | read (r : ReadItem) (T : Ts)
  /-- The sequencer decides a batch. -/
  | prepare (b : List Commit)
  /-- The log force completes. -/
  | publish
  /-- A priority transaction asks for claims: as it begins, or later with its snapshot. -/
  | claim (o : ℕ) (S : Option Ts) (wants : List (ReadItem × ClaimKind))
  /-- A priority transaction ends: committed, aborted, ended by an admin, too old, or its link lost. -/
  | release (o : ℕ)
  deriving DecidableEq, Repr

/-- The effect of one action. -/
def exec (cfg : Config) : Action → State → State
  | .tick d, s => { s with clock := s.clock + d }
  | .read r T, s => serve cfg s r T
  | .prepare b, s => (prepare cfg s b).1
  | .publish, s => publish s
  | .claim o S wants, s => grant s S (claimsOf o wants)
  | .release o, s => release s o

/-- The effect of a sequence of actions. -/
def run (cfg : Config) (s : State) (as : List Action) : State := as.foldl (fun s a => exec cfg a s) s

/-- The states some execution reaches from the empty node. -/
inductive Reach (cfg : Config) : State → Prop
  | init : Reach cfg State.init
  | step {s : State} (a : Action) : Reach cfg s → Reach cfg (exec cfg a s)

end Knowledge
