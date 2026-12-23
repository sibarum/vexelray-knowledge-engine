import KnowledgeProofs.Handoff

/-!
# Knowledge engine: a shard whose leader changes

Slice 7 plan §6.1. A shard is replicated with Raft, and one replica at a time leads: it serves reads and stamps
commits, as the single node does. When it is lost another takes over. Unlike a handoff
(`KnowledgeProofs/Handoff.lean`) the old leader does not take part. It may not know it was replaced, and may go on
serving reads.

What keeps it harmless is a **lease that is a timestamp, in the log**. A leader serves nothing above the highest
lease it knows to be committed. A new leader finds that lease in its own log, waits until its clock is past it, and
so stamps every commit above anything the old one can have served.

## The model

There is a leader for each **term**, with a log and a clock of its own. `log` is what is committed. A leader is not
told when it is replaced: every step of a leader is open to every term so far, not only the latest.

**Taken from Raft, and not proved here** (slice 7 plan N-3), as what the steps allow:

* only the latest term's leader adds to what is committed, and only from its own log (`commit`);
* a new leader's log is a prefix of some earlier leader's, and holds everything committed (`elect`).

A leader acts only once it is **open**: a record of its own term is committed (`Opts.waitOwn`). It then knows some
committed prefix of length `c`, any that agrees with its log. A leader's clock is any clock at all, except in
`acked_seen_after`.

A **promise** is a timestamp below which nothing more will be committed beyond some length of the log. A leader makes
one by serving a read, and by sending a closed timestamp to its followers, who serve stale reads beneath it.

## What is proved

* `log_rises`: commit timestamps rise along the committed log, across leaders, whatever their clocks.
* `reads_stay`: every read served, by any leader, replaced or not, and by any follower, returned what the committed
  log now holds at its timestamp. No bound on clocks.
* `commit_once`: no idempotency key is committed twice, though a commit is resent to a new leader.
* `committed_kept`: what is committed stays.
* `acked_seen_after`: a read at a leader, at its clock, sees every commit made before the read began, if that leader's
  clock and the committing leader's are within `maxOffset`.
* `failover_goes_through`: a failover under these rules, step by step, so the theorems are not about nothing.
* `no_lease_breaks_read` and `early_decide_twice`: without the lease, or without waiting for a record of its own,
  the properties fail.

The upper bound a lease sets is needed for reads and closed timestamps only. A commit may be stamped above it:
nothing here asks otherwise.

## Not covered

* Raft itself: that the two rules above hold, and that a leader is ever elected.
* Conflicts, guards and claims, which are `KnowledgeProofs/Model.lean`'s business: a leader decides as a single node
  does, over a log that holds everything committed. Expiry of idempotency keys, as in `Handoff.lean`.
-/

namespace Knowledge.Failover

/-- Which rules a leader keeps. -/
structure Opts where
  /-- How far apart clocks may be. A new leader waits this much past the lease. -/
  maxOffset : ℕ := 0
  /-- Reads stay at or below a committed lease, and a new leader waits for the last one to pass. -/
  lease : Bool := true
  /-- A leader acts only once a record of its own term is committed. -/
  waitOwn : Bool := true
  deriving DecidableEq, Repr

/-- What a record holds. -/
inductive Body where
  | entry (e : Entry)
  /-- Nothing is served above `E` until a later lease. -/
  | lease (E : Ts)
  deriving DecidableEq, Repr

/-- A record of the log: the term of the leader that wrote it, and what it holds. -/
structure Rec where
  term : ℕ
  body : Body
  deriving DecidableEq, Repr

def Rec.entry? (x : Rec) : Option Entry :=
  match x.body with
  | .entry e => some e
  | .lease _ => none

/-- The lease a record sets; `0` for a commit. -/
def Rec.until (x : Rec) : Ts :=
  match x.body with
  | .entry _ => 0
  | .lease E => E

/-- The commits in a log. -/
def entries (l : List Rec) : List Entry := l.filterMap Rec.entry?

/-- The highest commit timestamp in a log, or `0`. -/
def top (l : List Entry) : Ts := l.foldr (fun e m => max e.ts m) 0

/-- Nothing at or below `ts` will be committed at or past place `upto`. Made by the leader of term `by_`. -/
structure Promise where
  ts : Ts
  upto : ℕ
  by_ : ℕ
  deriving DecidableEq, Repr

/-- The shard. -/
structure St where
  /-- The latest term. -/
  term : ℕ
  /-- Each term's leader's log. -/
  logs : ℕ → List Rec
  /-- Each term's leader's clock. -/
  clock : ℕ → Ts
  /-- What is committed. -/
  log : List Rec
  promises : List Promise
  /-- Every read served, by leaders and followers. -/
  served : List Served

/-- Term `0`'s leader, with nothing in its log. -/
def St.init : St := ⟨0, fun _ => [], fun _ => 0, [], [], []⟩

/-- Leader `t`, knowing the first `c` records to be committed, may act. -/
def Open (o : Opts) (u : St) (t c : ℕ) : Prop :=
  t ≤ u.term ∧ c ≤ u.log.length ∧ u.log.take c <+: u.logs t ∧
    (o.waitOwn = true → ∃ x ∈ u.log.take c, x.term = t)

instance (o : Opts) (u : St) (t c : ℕ) : Decidable (Open o u t c) := by unfold Open; infer_instance

/-- `T` is at or below a lease the leader knows to be committed. -/
def Leased (o : Opts) (u : St) (c : ℕ) (T : Ts) : Prop :=
  o.lease = true → ∃ x ∈ u.log.take c, T ≤ x.until

instance (o : Opts) (u : St) (c : ℕ) (T : Ts) : Decidable (Leased o u c T) := by unfold Leased; infer_instance

/-- Leader `t` has waited out every lease of the leaders before it. -/
def Waited (o : Opts) (u : St) (t : ℕ) : Prop :=
  o.lease = true → ∀ x ∈ u.logs t, x.term < t → x.until + o.maxOffset < u.clock t

instance (o : Opts) (u : St) (t : ℕ) : Decidable (Waited o u t) := by unfold Waited; infer_instance

/-- The keys leader `t` knows to be decided: those it has applied, and those it has in flight itself. -/
def seen (u : St) (t c : ℕ) : List ℕ :=
  (entries (u.log.take c)).map Entry.idem ++
    (entries (((u.logs t).drop c).filter (·.term = t))).map Entry.idem

/-- No commit leader `t` still has in flight is at or below `T`. -/
def Clear (u : St) (t c : ℕ) (T : Ts) : Prop := ∀ e ∈ entries ((u.logs t).drop c), T < e.ts

instance (u : St) (t c : ℕ) (T : Ts) : Decidable (Clear u t c T) := by unfold Clear; infer_instance

/-- Leader `t` appends `x` to its log. -/
def St.push (u : St) (t : ℕ) (x : Rec) : St := { u with logs := Function.update u.logs t (u.logs t ++ [x]) }

/-- What can happen. -/
inductive Step where
  /-- Leader `t`'s clock advances. -/
  | tick (t d : ℕ)
  /-- A new leader, whose log is the first `k` records of leader `s`'s, and whose clock is `now`, or as far as its
  log has come. -/
  | elect (s k : ℕ) (now : Ts)
  /-- Leader `t` proposes a lease until `E`. -/
  | lease (t : ℕ) (E : Ts)
  /-- A commit arrives at leader `t`. Its `ts` is ignored; the leader stamps it. -/
  | propose (t c : ℕ) (e : Entry)
  /-- The latest leader's first `k` records are on a majority. -/
  | commit (k : ℕ)
  /-- A read of `r` at `T` arrives at leader `t`. -/
  | read (t c : ℕ) (r : ReadItem) (T : Ts)
  /-- Leader `t` tells its followers that nothing at or below `T` is still to come after its log. -/
  | close (t c : ℕ) (T : Ts)
  /-- A read of `r` at `T` arrives at a follower that has applied `m` records and heard promise `p`. -/
  | stale (p : Promise) (m : ℕ) (r : ReadItem) (T : Ts)

/-- The effect of one step. -/
def exec (o : Opts) : Step → St → St
  | .tick t d, u => { u with clock := Function.update u.clock t (u.clock t + d) }
  | .elect s k now, u =>
    if s ≤ u.term ∧ u.log <+: (u.logs s).take k then
      { u with
        term := u.term + 1
        logs := Function.update u.logs (u.term + 1) ((u.logs s).take k)
        clock := Function.update u.clock (u.term + 1) (max now (top (entries ((u.logs s).take k)))) }
    else u
  | .lease t E, u => if t ≤ u.term then u.push t ⟨t, .lease E⟩ else u
  | .propose t c e, u =>
    if Open o u t c ∧ Waited o u t ∧ e.idem ∉ seen u t c then
      { u.push t ⟨t, .entry { e with ts := u.clock t + 1 }⟩ with
        clock := Function.update u.clock t (u.clock t + 1) }
    else u
  | .commit k, u =>
    if u.log <+: (u.logs u.term).take k then { u with log := (u.logs u.term).take k } else u
  | .read t c r T, u =>
    if Open o u t c ∧ T ≤ u.clock t ∧ Leased o u c T ∧ Clear u t c T then
      { u with
        promises := ⟨T, c, t⟩ :: u.promises
        served := ⟨r, T, visible (entries (u.log.take c)) r T⟩ :: u.served }
    else u
  | .close t c T, u =>
    if Open o u t c ∧ T ≤ u.clock t ∧ Leased o u c T then
      { u with promises := ⟨T, (u.logs t).length, t⟩ :: u.promises }
    else u
  | .stale p m r T, u =>
    if p ∈ u.promises ∧ T ≤ p.ts ∧ p.upto ≤ m ∧ m ≤ u.log.length then
      { u with served := ⟨r, T, visible (entries (u.log.take m)) r T⟩ :: u.served }
    else u

/-- The effect of a sequence of steps. -/
def run (o : Opts) (u : St) (as : List Step) : St := as.foldl (fun u a => exec o a u) u

/-- The states some execution reaches. -/
inductive Reach (o : Opts) : St → Prop
  | init : Reach o St.init
  | step {u : St} (a : Step) : Reach o u → Reach o (exec o a u)

theorem reach_run {o : Opts} {u : St} (h : Reach o u) (as : List Step) : Reach o (run o u as) := by
  induction as generalizing u with
  | nil => exact h
  | cons a as ih => exact ih (.step a h)

/-! ## Lists -/

theorem mem_entries {l : List Rec} {e : Entry} : e ∈ entries l ↔ ∃ x ∈ l, x.body = .entry e := by
  unfold entries
  rw [List.mem_filterMap]
  refine exists_congr fun x => and_congr_right fun _ => ?_
  unfold Rec.entry?
  split <;> simp_all

theorem entries_append (a b : List Rec) : entries (a ++ b) = entries a ++ entries b := by
  simp [entries, List.filterMap_append]

theorem le_top {l : List Entry} {e : Entry} (h : e ∈ l) : e.ts ≤ top l := by
  induction l with
  | nil => simp at h
  | cons a l ih =>
    change e.ts ≤ max a.ts (top l)
    rcases List.mem_cons.1 h with rfl | h
    · exact le_max_left _ _
    · exact le_max_of_le_right (ih h)

theorem mem_drop_iff {l : List Rec} {n : ℕ} {x : Rec} : x ∈ l.drop n ↔ ∃ i, n ≤ i ∧ l[i]? = some x := by
  constructor
  · intro h
    obtain ⟨j, hj⟩ := List.mem_iff_getElem?.1 h
    rw [List.getElem?_drop] at hj
    exact ⟨n + j, Nat.le_add_right _ _, hj⟩
  · rintro ⟨i, hi, hx⟩
    refine List.mem_iff_getElem?.2 ⟨i - n, ?_⟩
    rw [List.getElem?_drop, Nat.add_sub_cancel' hi]
    exact hx

/-- What a prefix holds, the longer list holds in the same place. -/
theorem prefix_get {a b : List Rec} (h : a <+: b) {i : ℕ} {x : Rec} (hx : a[i]? = some x) : b[i]? = some x := by
  obtain ⟨t, rfl⟩ := h
  rw [List.getElem?_append_left (List.getElem?_eq_some_iff.1 hx).1]
  exact hx

theorem take_of_prefix {a b : List Rec} (h : a <+: b) {c : ℕ} (hc : c ≤ a.length) : a.take c = b.take c := by
  obtain ⟨t, rfl⟩ := h
  rw [List.take_append_of_le_length hc]

/-! ## The invariant -/

/-- How a record stands to a later one in the same log. -/
def Before (x y : Rec) : Prop :=
  x.term ≤ y.term ∧ ∀ b, y.body = .entry b →
    (∀ a, x.body = .entry a → a.ts < b.ts) ∧ (x.term < y.term → x.until < b.ts)

/-- What holds of the logs, whatever is served. -/
structure Core (o : Opts) (u : St) : Prop where
  fresh : ∀ t, u.term < t → u.logs t = []
  /-- A leader's log holds no record of a later term. -/
  terms : ∀ t, ∀ x ∈ u.logs t, x.term ≤ t
  sorted : ∀ t, (u.logs t).Pairwise Before
  /-- Raft's log matching: a record's term has it in its own log, and all that is before it. -/
  matching : ∀ s i x, (u.logs s)[i]? = some x → (u.logs s).take (i + 1) <+: u.logs x.term
  live : u.log <+: u.logs u.term
  once : ∀ t, ((entries (u.logs t)).map Entry.idem).Nodup
  /-- A leader's clock is at or past every commit in its log. -/
  clocked : ∀ t, ∀ e ∈ entries (u.logs t), e.ts ≤ u.clock t
  /-- A leader that has stamped a commit has waited. -/
  waited : ∀ t, ∀ y ∈ u.logs t, y.term = t → (∃ b, y.body = .entry b) →
    ∀ x ∈ u.logs t, x.term < t → x.until + o.maxOffset < u.clock t

/-- What holds of a promise. -/
structure Kept (u : St) (p : Promise) : Prop where
  known : p.by_ ≤ u.term
  clock : p.ts ≤ u.clock p.by_
  own : ∃ x ∈ u.log, x.term = p.by_
  leased : ∃ x ∈ u.log, x.term ≤ p.by_ ∧ p.ts ≤ x.until
  /-- Whatever may still be committed past its place is above it. -/
  cover : ∀ t, u.log <+: u.logs t → ∀ e ∈ entries ((u.logs t).drop p.upto), p.ts < e.ts

/-- What holds of a read: it lies under a promise, and returned a committed prefix past the promise's place. -/
def Good (u : St) (sv : Served) : Prop :=
  ∃ p ∈ u.promises, sv.ts ≤ p.ts ∧ ∃ m, p.upto ≤ m ∧ m ≤ u.log.length ∧
    sv.result = visible (entries (u.log.take m)) sv.item sv.ts

structure Inv (o : Opts) (u : St) : Prop where
  core : Core o u
  kept : ∀ p ∈ u.promises, Kept u p
  good : ∀ sv ∈ u.served, Good u sv

theorem inv_init (o : Opts) : Inv o St.init where
  core := by constructor <;> simp [St.init, entries]
  kept := by simp [St.init]
  good := by simp [St.init]

/-! ### Appending to a leader's log -/

theorem push_logs (u : St) (t s : ℕ) (x : Rec) :
    (u.push t x).logs s = if s = t then u.logs t ++ [x] else u.logs s := by
  simp [St.push, Function.update_apply]

/-- A log that has just been added to holds everything committed only if it did before. -/
theorem live_of_push {o : Opts} {u : St} (h : Core o u) {t : ℕ} {x : Rec} (hx : x.term = t) {s : ℕ}
    (hl : u.log <+: (u.push t x).logs s) : u.log <+: u.logs s := by
  rw [push_logs] at hl
  split at hl
  · next hs =>
    subst hs
    rcases List.prefix_concat_iff.1 hl with heq | hp
    · exfalso
      have hget : u.log[(u.logs s).length]? = some x := by rw [heq]; simp
      have hm := h.matching _ _ _ (prefix_get h.live hget)
      rw [hx] at hm
      have hlen := hm.length_le
      have h1 : (u.logs s).length < (u.logs u.term).length :=
        (List.getElem?_eq_some_iff.1 (prefix_get h.live hget)).1
      rw [List.length_take] at hlen
      omega
    · exact hp
  · exact hl

theorem core_push {o : Opts} {u : St} (h : Core o u) {t : ℕ} {x : Rec} {ck : Ts} (ht : t ≤ u.term)
    (hx : x.term = t) (hb : ∀ y ∈ u.logs t, Before y x) (hck : u.clock t ≤ ck)
    (hi : ∀ e, x.body = .entry e → e.idem ∉ (entries (u.logs t)).map Entry.idem ∧ e.ts ≤ ck ∧
      ∀ y ∈ u.logs t, y.term < t → y.until + o.maxOffset < ck) :
    Core o { u.push t x with clock := Function.update u.clock t ck } := by
  have hmem : ∀ {s y}, y ∈ (u.push t x).logs s → y ∈ u.logs s ∨ (s = t ∧ y = x) := by
    intro s y hy
    rw [push_logs] at hy
    split at hy
    · next hs =>
      subst hs
      rcases List.mem_append.1 hy with hy | hy
      · exact .inl hy
      · exact .inr ⟨rfl, List.mem_singleton.1 hy⟩
    · exact .inl hy
  have hgrow : ∀ s, u.logs s <+: (u.push t x).logs s := by
    intro s
    rw [push_logs]
    split
    · next hs => subst hs; exact List.prefix_append _ _
    · exact List.prefix_rfl
  refine ⟨fun s hs => ?_, fun s y hy => ?_, fun s => ?_, fun s i y hy => ?_, h.live.trans (hgrow _), fun s => ?_,
    fun s e he => ?_, fun s y hy hys hyb z hz hzs => ?_⟩
  · change (u.push t x).logs s = []
    change u.term < s at hs
    rw [push_logs, if_neg (by omega)]
    exact h.fresh s hs
  · rcases hmem hy with hy | ⟨rfl, rfl⟩
    · exact h.terms s y hy
    · exact hx.le
  · change ((u.push t x).logs s).Pairwise Before
    rw [push_logs]
    split
    · rw [List.pairwise_append]
      exact ⟨h.sorted t, List.pairwise_singleton _ _, fun a ha b hb' => by
        rw [List.mem_singleton] at hb'; subst hb'; exact hb a ha⟩
    · exact h.sorted s
  · change ((u.push t x).logs s)[i]? = some y at hy
    change ((u.push t x).logs s).take (i + 1) <+: (u.push t x).logs y.term
    by_cases hold : i < (u.logs s).length
    · have hy' : (u.logs s)[i]? = some y := by
        have h1 : (u.logs s)[i]? = some (u.logs s)[i] := List.getElem?_eq_getElem hold
        have h2 := prefix_get (hgrow s) h1
        rw [hy] at h2
        rw [h1, Option.some.inj h2]
      rw [← take_of_prefix (hgrow s) (c := i + 1) hold]
      exact (h.matching s i y hy').trans (hgrow _)
    · have hs : s = t := by
        by_contra hne
        rw [push_logs, if_neg hne] at hy
        exact hold (List.getElem?_eq_some_iff.1 hy).1
      subst hs
      have hyx : y = x := by
        have hmemy : y ∈ (((u.push s x).logs s)).drop (u.logs s).length := mem_drop_iff.2 ⟨i, by omega, hy⟩
        rw [push_logs, if_pos rfl, List.drop_left] at hmemy
        exact List.mem_singleton.1 hmemy
      subst hyx
      rw [hx]
      exact List.take_prefix _ _
  · change ((entries ((u.push t x).logs s)).map Entry.idem).Nodup
    rw [push_logs]
    split
    · rw [entries_append, List.map_append, List.nodup_append]
      refine ⟨h.once t, ?_, fun a ha b hb' => ?_⟩
      · cases hbx : x.body <;> simp [entries, Rec.entry?, hbx]
      · obtain ⟨e, he, rfl⟩ := List.mem_map.1 hb'
        obtain ⟨z, hz, hze⟩ := mem_entries.1 he
        rw [List.mem_singleton] at hz
        subst hz
        exact fun hab => (hi e hze).1 (hab ▸ ha)
    · exact h.once s
  · change e.ts ≤ Function.update u.clock t ck s
    obtain ⟨y, hy, hye⟩ := mem_entries.1 he
    rw [Function.update_apply]
    rcases hmem hy with hy | ⟨rfl, rfl⟩
    · have := h.clocked s e (mem_entries.2 ⟨y, hy, hye⟩)
      split
      · next hs => subst hs; exact this.trans hck
      · exact this
    · rw [if_pos rfl]; exact (hi e hye).2.1
  · change z.until + o.maxOffset < Function.update u.clock t ck s
    rw [Function.update_apply]
    have hz' : z ∈ u.logs s := by
      rcases hmem hz with hz | ⟨rfl, rfl⟩
      · exact hz
      · omega
    rcases hmem hy with hy | ⟨rfl, rfl⟩
    · have := h.waited s y hy hys hyb z hz' hzs
      split
      · next hs => subst hs; exact this.trans_le hck
      · exact this
    · rw [if_pos rfl]
      obtain ⟨b, hb'⟩ := hyb
      exact (hi b hb').2.2 z hz' hzs

/-- A promise is kept when leader `t` appends, if what it appends is above every lease of the leaders before it and
above its own clock. -/
theorem kept_push {o : Opts} {u : St} (h : Core o u) {p : Promise} (hp : Kept u p) {t : ℕ} {x : Rec} {ck : Ts}
    (hx : x.term = t) (hck : u.clock t ≤ ck)
    (hi : ∀ e, x.body = .entry e → u.clock t < e.ts ∧ ∀ y ∈ u.logs t, y.term < t → y.until < e.ts) :
    Kept { u.push t x with clock := Function.update u.clock t ck } p := by
  refine ⟨hp.known, ?_, hp.own, hp.leased, fun s hl e he => ?_⟩
  · change p.ts ≤ Function.update u.clock t ck p.by_
    rw [Function.update_apply]
    split
    · next hs => have := hp.clock; rw [hs] at this; exact this.trans hck
    · exact hp.clock
  · have hl' : u.log <+: u.logs s := live_of_push h hx hl
    change e ∈ entries (((u.push t x).logs s).drop p.upto) at he
    rw [push_logs] at he
    split at he
    · next hs =>
      subst hs
      rw [List.drop_append, entries_append] at he
      rcases List.mem_append.1 he with he | he
      · exact hp.cover s hl' e he
      · obtain ⟨y, hy, hye⟩ := mem_entries.1 he
        have hyx := List.mem_singleton.1 (List.mem_of_mem_drop hy)
        subst hyx
        obtain ⟨h1, h2⟩ := hi e hye
        obtain ⟨w, hw, hwt⟩ := hp.own
        have hws : p.by_ ≤ s := hwt ▸ h.terms s w (hl'.subset hw)
        rcases hws.eq_or_lt with heq | hlt
        · exact (heq ▸ hp.clock).trans_lt h1
        · obtain ⟨z, hz, hzt, hzl⟩ := hp.leased
          exact hzl.trans_lt (h2 z (hl'.subset hz) (hzt.trans_lt hlt))
    · exact hp.cover s hl' e he

/-! ### Making a promise -/

/-- A leader that is open, at or below its clock and a lease it knows to be committed, and with nothing in flight at or
below `T` past place `n`, may promise `T`: no other leader's log that may still be committed breaks it. -/
theorem kept_new {o : Opts} (hw : o.waitOwn = true) (hls : o.lease = true) {u : St} (h : Core o u) {t c n : ℕ}
    {T : Ts} (ho : Open o u t c) (hT : T ≤ u.clock t) (hl : Leased o u c T) (hcn : c ≤ n)
    (hcl : ∀ e ∈ entries ((u.logs t).drop n), T < e.ts) : Kept u ⟨T, n, t⟩ := by
  obtain ⟨ht, hc, hpre, hown⟩ := ho
  obtain ⟨w, hwm, hwt⟩ := hown hw
  obtain ⟨z, hzm, hzl⟩ := hl hls
  have hzt : z.term ≤ t := h.terms t z (hpre.subset hzm)
  refine ⟨ht, hT, ⟨w, List.mem_of_mem_take hwm, hwt⟩, ⟨z, List.mem_of_mem_take hzm, hzt, hzl⟩,
    fun s hs e he => ?_⟩
  change e ∈ entries ((u.logs s).drop n) at he
  change T < e.ts
  obtain ⟨y, hy, hye⟩ := mem_entries.1 he
  have hsplit := h.sorted s
  rw [← List.take_append_drop n (u.logs s), List.pairwise_append] at hsplit
  have hin : ∀ a ∈ u.log.take c, Before a y := fun a ha => by
    rw [take_of_prefix hs hc] at ha
    exact hsplit.2.2 a (List.take_subset_take_left _ hcn ha) y hy
  have hty : t ≤ y.term := hwt ▸ (hin w hwm).1
  rcases hty.eq_or_lt with heq | hlt
  · obtain ⟨i, hi, hyi⟩ := mem_drop_iff.1 hy
    have hm := h.matching s i y hyi
    rw [← heq] at hm
    have hget : (u.logs t)[i]? = some y :=
      prefix_get hm (by rw [List.getElem?_take_of_lt (Nat.lt_succ_self i)]; exact hyi)
    exact hcl e (mem_entries.2 ⟨y, mem_drop_iff.2 ⟨i, hi, hget⟩, hye⟩)
  · exact hzl.trans_lt (((hin z hzm).2 e hye).2 (hzt.trans_lt hlt))

/-! ### Every step keeps it -/

/-- What a leader that is open does not know to be decided is in no record of its log. -/
theorem not_seen {o : Opts} (hw : o.waitOwn = true) {u : St} (h : Core o u) {t c k : ℕ} (ho : Open o u t c)
    (hk : k ∉ seen u t c) : k ∉ (entries (u.logs t)).map Entry.idem := by
  obtain ⟨-, hc, hpre, hown⟩ := ho
  obtain ⟨w, hwm, hwt⟩ := hown hw
  have hlen : (u.log.take c).length = c := by rw [List.length_take]; omega
  have htake : u.log.take c = (u.logs t).take c := by
    have := take_of_prefix hpre (c := c) hlen.ge
    rwa [List.take_take, Nat.min_self] at this
  intro hmem
  apply hk
  unfold seen
  rw [← List.take_append_drop c (u.logs t), entries_append, List.map_append] at hmem
  rw [htake]
  rcases List.mem_append.1 hmem with hm | hm
  · exact List.mem_append_left _ hm
  · refine List.mem_append_right _ ?_
    obtain ⟨e, he, rfl⟩ := List.mem_map.1 hm
    obtain ⟨y, hy, hye⟩ := mem_entries.1 he
    refine List.mem_map.2 ⟨e, mem_entries.2 ⟨y, List.mem_filter.2 ⟨hy, ?_⟩, hye⟩, rfl⟩
    have hsplit := h.sorted t
    rw [← List.take_append_drop c (u.logs t), List.pairwise_append] at hsplit
    have h1 := (hsplit.2.2 w (htake ▸ hwm) y hy).1
    have h2 := h.terms t y (List.mem_of_mem_drop hy)
    simp only [decide_eq_true_eq]
    omega

theorem inv_exec {o : Opts} (hw : o.waitOwn = true) (hls : o.lease = true) {u : St} (h : Inv o u) (a : Step) :
    Inv o (exec o a u) := by
  have hC := h.core
  cases a with
  | tick t d =>
    have hle : ∀ s, u.clock s ≤ Function.update u.clock t (u.clock t + d) s := fun s => by
      rw [Function.update_apply]; split
      · next hs => subst hs; exact Nat.le_add_right _ _
      · exact le_rfl
    exact ⟨⟨hC.fresh, hC.terms, hC.sorted, hC.matching, hC.live, hC.once,
        fun s e he => (hC.clocked s e he).trans (hle s),
        fun s y hy hys hyb z hz hzs => (hC.waited s y hy hys hyb z hz hzs).trans_le (hle s)⟩,
      fun p hp => let k := h.kept p hp; ⟨k.known, k.clock.trans (hle _), k.own, k.leased, k.cover⟩, h.good⟩
  | elect s k now =>
    change Inv o (if s ≤ u.term ∧ u.log <+: (u.logs s).take k then _ else u)
    split
    · next hg =>
      obtain ⟨hs, hl⟩ := hg
      have hpre : (u.logs s).take k <+: u.logs s := List.take_prefix _ _
      have hlog : ∀ r, Function.update u.logs (u.term + 1) ((u.logs s).take k) r =
          if r = u.term + 1 then (u.logs s).take k else u.logs r := fun r => Function.update_apply _ _ _ _
      have hold : ∀ x : Rec, x.term ≤ u.term →
          Function.update u.logs (u.term + 1) ((u.logs s).take k) x.term = u.logs x.term := fun x hx => by
        rw [hlog, if_neg (by omega)]
      refine ⟨⟨fun t ht => ?_, fun t x hx => ?_, fun t => ?_, fun t i x hx => ?_, ?_, fun t => ?_, fun t e he => ?_,
        fun t y hy hyt hyb z hz hzt => ?_⟩, fun p hp => ?_, h.good⟩
      · change u.term + 1 < t at ht
        change Function.update u.logs (u.term + 1) ((u.logs s).take k) t = []
        rw [hlog, if_neg (by omega)]
        exact hC.fresh t (by omega)
      · change x ∈ Function.update u.logs (u.term + 1) ((u.logs s).take k) t at hx
        rw [hlog] at hx
        split at hx
        · have := hC.terms s x (hpre.subset hx); omega
        · exact hC.terms t x hx
      · change (Function.update u.logs (u.term + 1) ((u.logs s).take k) t).Pairwise Before
        rw [hlog]
        split
        · exact (hC.sorted s).sublist hpre.sublist
        · exact hC.sorted t
      · change (Function.update u.logs (u.term + 1) ((u.logs s).take k) t)[i]? = some x at hx
        change (Function.update u.logs (u.term + 1) ((u.logs s).take k) t).take (i + 1) <+:
          Function.update u.logs (u.term + 1) ((u.logs s).take k) x.term
        rw [hlog] at hx
        rw [hlog t]
        split at hx
        · next ht =>
          have hx' := prefix_get hpre hx
          have hxt : x.term ≤ u.term := (hC.terms s x (List.mem_of_getElem? hx')).trans hs
          rw [if_pos ht, hold x hxt, take_of_prefix hpre (c := i + 1) (List.getElem?_eq_some_iff.1 hx).1]
          exact hC.matching s i x hx'
        · next ht =>
          have hxt : x.term ≤ u.term := by
            by_contra hcon
            by_cases h1 : u.term < t
            · rw [hC.fresh t h1] at hx; simp at hx
            · have := hC.terms t x (List.mem_of_getElem? hx); omega
          rw [if_neg ht, hold x hxt]
          exact hC.matching t i x hx
      · change u.log <+: Function.update u.logs (u.term + 1) ((u.logs s).take k) (u.term + 1)
        rw [Function.update_self]
        exact hl
      · change ((entries (Function.update u.logs (u.term + 1) ((u.logs s).take k) t)).map Entry.idem).Nodup
        rw [hlog]
        split
        · exact (hC.once s).sublist ((hpre.sublist.filterMap _).map _)
        · exact hC.once t
      · change e ∈ entries (Function.update u.logs (u.term + 1) ((u.logs s).take k) t) at he
        change e.ts ≤ Function.update u.clock (u.term + 1) _ t
        rw [hlog] at he
        rw [Function.update_apply]
        split at he
        · next ht => rw [if_pos ht]; exact le_max_of_le_right (le_top he)
        · next ht => rw [if_neg ht]; exact hC.clocked t e he
      · change y ∈ Function.update u.logs (u.term + 1) ((u.logs s).take k) t at hy
        change z ∈ Function.update u.logs (u.term + 1) ((u.logs s).take k) t at hz
        change z.until + o.maxOffset < Function.update u.clock (u.term + 1) _ t
        rw [hlog] at hy hz
        rw [Function.update_apply]
        split at hy
        · have := hC.terms s y (hpre.subset hy); omega
        · next ht =>
          rw [if_neg ht] at hz ⊢
          exact hC.waited t y hy hyt hyb z hz hzt
      · have hk := h.kept p hp
        refine ⟨Nat.le_succ_of_le hk.known, ?_, hk.own, hk.leased, fun t ht e he => ?_⟩
        · change p.ts ≤ Function.update u.clock (u.term + 1) _ p.by_
          have := hk.known
          rw [Function.update_apply, if_neg (by omega)]
          exact hk.clock
        · change u.log <+: Function.update u.logs (u.term + 1) ((u.logs s).take k) t at ht
          change e ∈ entries ((Function.update u.logs (u.term + 1) ((u.logs s).take k) t).drop p.upto) at he
          rw [hlog] at ht he
          split at he
          · refine hk.cover s (hl.trans hpre) e ?_
            obtain ⟨y, hy, hye⟩ := mem_entries.1 he
            obtain ⟨i, hi, hyi⟩ := mem_drop_iff.1 hy
            exact mem_entries.2 ⟨y, mem_drop_iff.2 ⟨i, hi, prefix_get hpre hyi⟩, hye⟩
          · next hne => rw [if_neg hne] at ht; exact hk.cover t ht e he
    · exact h
  | lease t E =>
    change Inv o (if t ≤ u.term then _ else u)
    split
    · next ht =>
      have hsame : u.push t ⟨t, .lease E⟩ =
          { u.push t ⟨t, .lease E⟩ with clock := Function.update u.clock t (u.clock t) } := by
        rw [Function.update_eq_self]; rfl
      rw [hsame]
      refine ⟨core_push hC ht rfl (fun y hy => ⟨hC.terms t y hy, fun b hb => by simp at hb⟩) le_rfl
        (fun e he => by simp at he), fun p hp => ?_, h.good⟩
      exact kept_push hC (h.kept p hp) rfl le_rfl (fun e he => by simp at he)
    · exact h
  | propose t c e =>
    change Inv o (if Open o u t c ∧ Waited o u t ∧ e.idem ∉ seen u t c then _ else u)
    split
    · next hg =>
      obtain ⟨ho, hwt, hn⟩ := hg
      have hwt := hwt hls
      refine ⟨core_push hC ho.1 rfl (fun y hy => ⟨hC.terms t y hy, fun b hb => ?_⟩) (Nat.le_succ _) (fun b hb => ?_),
        fun p hp => ?_, h.good⟩
      · obtain rfl := Body.entry.inj hb
        refine ⟨fun a ha => ?_, fun hlt => ?_⟩
        · exact Nat.lt_succ_of_le (hC.clocked t a (mem_entries.2 ⟨y, hy, ha⟩))
        · have := hwt y hy hlt
          change y.until < u.clock t + 1
          omega
      · obtain rfl := Body.entry.inj hb
        exact ⟨not_seen hw hC ho hn, le_rfl, fun y hy hlt => (hwt y hy hlt).trans (Nat.lt_succ_self _)⟩
      · refine kept_push hC (h.kept p hp) rfl (Nat.le_succ _) (fun b hb => ?_)
        obtain rfl := Body.entry.inj hb
        refine ⟨Nat.lt_succ_self _, fun y hy hlt => ?_⟩
        have := hwt y hy hlt
        change y.until < u.clock t + 1
        omega
    · exact h
  | commit k =>
    change Inv o (if u.log <+: (u.logs u.term).take k then _ else u)
    split
    · next hl =>
      refine ⟨⟨hC.fresh, hC.terms, hC.sorted, hC.matching, List.take_prefix _ _, hC.once, hC.clocked, hC.waited⟩,
        fun p hp => ?_, fun sv hsv => ?_⟩
      · have hk := h.kept p hp
        obtain ⟨x, hx, hxt⟩ := hk.own
        obtain ⟨z, hz, hzt⟩ := hk.leased
        exact ⟨hk.known, hk.clock, ⟨x, hl.subset hx, hxt⟩, ⟨z, hl.subset hz, hzt⟩,
          fun t ht e he => hk.cover t (hl.trans ht) e he⟩
      · obtain ⟨p, hp, hle, m, hpm, hm, hres⟩ := h.good sv hsv
        refine ⟨p, hp, hle, m, hpm, hm.trans hl.length_le, ?_⟩
        change sv.result = visible (entries (((u.logs u.term).take k).take m)) sv.item sv.ts
        rw [← take_of_prefix hl hm]
        exact hres
    · exact h
  | read t c r T =>
    change Inv o (if Open o u t c ∧ T ≤ u.clock t ∧ Leased o u c T ∧ Clear u t c T then _ else u)
    split
    · next hg =>
      obtain ⟨ho, hT, hl, hcl⟩ := hg
      have hnew : Kept u ⟨T, c, t⟩ := kept_new hw hls hC ho hT hl le_rfl hcl
      refine ⟨⟨hC.fresh, hC.terms, hC.sorted, hC.matching, hC.live, hC.once, hC.clocked, hC.waited⟩, fun p hp => ?_,
        fun sv hsv => ?_⟩
      · have hk : Kept u p := by
          rcases List.mem_cons.1 hp with rfl | hp
          · exact hnew
          · exact h.kept p hp
        exact ⟨hk.known, hk.clock, hk.own, hk.leased, hk.cover⟩
      · rcases List.mem_cons.1 hsv with rfl | hsv
        · exact ⟨_, List.mem_cons_self, le_rfl, c, le_rfl, ho.2.1, rfl⟩
        · obtain ⟨p, hp, hrest⟩ := h.good sv hsv
          exact ⟨p, List.mem_cons_of_mem _ hp, hrest⟩
    · exact h
  | close t c T =>
    change Inv o (if Open o u t c ∧ T ≤ u.clock t ∧ Leased o u c T then _ else u)
    split
    · next hg =>
      obtain ⟨ho, hT, hl⟩ := hg
      have hcn : c ≤ (u.logs t).length := by
        have := ho.2.2.1.length_le
        rw [List.length_take] at this
        have := ho.2.1
        omega
      have hnew : Kept u ⟨T, (u.logs t).length, t⟩ :=
        kept_new hw hls hC ho hT hl hcn (by simp [entries])
      refine ⟨⟨hC.fresh, hC.terms, hC.sorted, hC.matching, hC.live, hC.once, hC.clocked, hC.waited⟩, fun p hp => ?_,
        fun sv hsv => ?_⟩
      · have hk : Kept u p := by
          rcases List.mem_cons.1 hp with rfl | hp
          · exact hnew
          · exact h.kept p hp
        exact ⟨hk.known, hk.clock, hk.own, hk.leased, hk.cover⟩
      · obtain ⟨p, hp, hrest⟩ := h.good sv hsv
        exact ⟨p, List.mem_cons_of_mem _ hp, hrest⟩
    · exact h
  | stale p m r T =>
    change Inv o (if p ∈ u.promises ∧ T ≤ p.ts ∧ p.upto ≤ m ∧ m ≤ u.log.length then _ else u)
    split
    · next hg =>
      refine ⟨⟨hC.fresh, hC.terms, hC.sorted, hC.matching, hC.live, hC.once, hC.clocked, hC.waited⟩,
        fun q hq => let k := h.kept q hq; ⟨k.known, k.clock, k.own, k.leased, k.cover⟩, fun sv hsv => ?_⟩
      rcases List.mem_cons.1 hsv with rfl | hsv
      · exact ⟨p, hg.1, hg.2.1, m, hg.2.2.1, hg.2.2.2, rfl⟩
      · exact h.good sv hsv
    · exact h

theorem inv {o : Opts} (hw : o.waitOwn = true) (hls : o.lease = true) {u : St} (h : Reach o u) : Inv o u := by
  induction h with
  | init => exact inv_init o
  | step a _ ih => exact inv_exec hw hls ih a

/-! ## The theorems -/

/-- **Commit timestamps rise along the committed log**, across any number of leaders and whatever their clocks. -/
theorem log_rises {o : Opts} (hw : o.waitOwn = true) (hls : o.lease = true) {u : St} (h : Reach o u) :
    (entries u.log).Pairwise (fun a b => a.ts < b.ts) := by
  have hC := (inv hw hls h).core
  have hs := (hC.sorted u.term).sublist hC.live.sublist
  unfold entries
  rw [List.pairwise_filterMap]
  refine hs.imp fun {x y} hxy a ha b hb => ?_
  have hx : x.body = .entry a := by
    obtain ⟨z, hz, hze⟩ := mem_entries.1 (show a ∈ entries [x] by simp [entries, ha])
    rw [List.mem_singleton] at hz; exact hz ▸ hze
  have hy : y.body = .entry b := by
    obtain ⟨z, hz, hze⟩ := mem_entries.1 (show b ∈ entries [y] by simp [entries, hb])
    rw [List.mem_singleton] at hz; exact hz ▸ hze
  exact (hxy.2 b hy).1 a hx

/-- **No read is changed by a later leader's commit.** Every read ever served, by a leader or a follower, and by a
leader that had been replaced without knowing it, returned what the committed log now holds at its timestamp. -/
theorem reads_stay {o : Opts} (hw : o.waitOwn = true) (hls : o.lease = true) {u : St} (h : Reach o u) {sv : Served}
    (hsv : sv ∈ u.served) : sv.result = visible (entries u.log) sv.item sv.ts := by
  have hI := inv hw hls h
  obtain ⟨p, hp, hle, m, hpm, -, hres⟩ := hI.good sv hsv
  rw [hres]
  conv_rhs => rw [← List.take_append_drop m u.log]
  rw [entries_append, Handoff.visible_append, visible_eq_nil (l := entries (u.log.drop m)), List.append_nil]
  intro e he k _ _
  obtain ⟨y, hy, hye⟩ := mem_entries.1 he
  obtain ⟨i, hi, hyi⟩ := mem_drop_iff.1 hy
  exact hle.trans_lt ((hI.kept p hp).cover u.term hI.core.live e
    (mem_entries.2 ⟨y, mem_drop_iff.2 ⟨i, hpm.trans hi, prefix_get hI.core.live hyi⟩, hye⟩))

/-- **No commit is applied twice**, though it is resent to a new leader. -/
theorem commit_once {o : Opts} (hw : o.waitOwn = true) (hls : o.lease = true) {u : St} (h : Reach o u) :
    ((entries u.log).map Entry.idem).Nodup := by
  have hC := (inv hw hls h).core
  exact (hC.once u.term).sublist ((hC.live.sublist.filterMap _).map _)

/-- **What is committed stays.** -/
theorem committed_kept (o : Opts) (u : St) (as : List Step) : u.log <+: (run o u as).log := by
  induction as generalizing u with
  | nil => exact List.prefix_rfl
  | cons a as ih =>
    refine List.IsPrefix.trans ?_ (ih (exec o a u))
    cases a <;> simp only [exec, St.push] <;> (try split) <;> first | exact List.prefix_rfl | assumption

/-- **A read sees every commit made before it began.** `x` is a commit already in the log, by the leader of term
`x.term`. Leader `t`, replaced or not, serves a read at its clock. If its clock is within `maxOffset` of the
committing leader's, the read sees the commit. -/
theorem acked_seen_after {o : Opts} (hw : o.waitOwn = true) (hls : o.lease = true) {u : St} (h : Reach o u) {t c : ℕ}
    (ho : Open o u t c) (hl : Leased o u c (u.clock t)) (hcl : Clear u t c (u.clock t)) {x : Rec} {e : Entry}
    (hx : x ∈ u.log) (he : x.body = .entry e) (hsync : u.clock x.term ≤ u.clock t + o.maxOffset) :
    e ∈ entries (u.log.take c) ∧ e.ts ≤ u.clock t := by
  have hC := (inv hw hls h).core
  obtain ⟨-, hc, hpre, hown⟩ := ho
  obtain ⟨w, hwm, hwt⟩ := hown hw
  obtain ⟨i, hi⟩ := List.mem_iff_getElem?.1 hx
  have hi' := prefix_get hC.live hi
  have hm := hC.matching _ _ _ hi'
  have hsort := hC.sorted u.term
  -- whatever stands before `x` in the log is in its leader's log too
  have hbefore : ∀ j z, u.log[j]? = some z → z.term < x.term → z ∈ u.logs x.term := fun j z hj hlt => by
    have hj' := prefix_get hC.live hj
    have hji : j < i := by
      by_contra hcon
      rcases (Nat.le_of_not_lt hcon).eq_or_lt with heq | hgt
      · subst heq; rw [hi] at hj; rw [Option.some.inj hj] at hlt; omega
      · obtain ⟨hjl, hje⟩ := List.getElem?_eq_some_iff.1 hj'
        obtain ⟨hil, hie⟩ := List.getElem?_eq_some_iff.1 hi'
        have := (List.pairwise_iff_getElem.1 hsort i j hil hjl hgt).1
        rw [hje, hie] at this
        omega
    exact List.mem_of_getElem? (prefix_get hm (by
      rw [List.getElem?_take_of_lt (show j < i + 1 by omega)]; exact hj'))
  have hxin : x ∈ u.logs x.term := List.mem_of_getElem? (prefix_get hm (by
    rw [List.getElem?_take_of_lt (Nat.lt_succ_self i)]; exact hi'))
  rcases Nat.lt_or_ge t x.term with hlt | hge
  · -- a replaced leader: its lease has run out
    exfalso
    obtain ⟨z, hzm, hzl⟩ := hl hls
    have hzt : z.term < x.term := (hC.terms t z (hpre.subset hzm)).trans_lt hlt
    obtain ⟨j, hj⟩ := List.mem_iff_getElem?.1 (List.mem_of_mem_take hzm)
    have := hC.waited x.term x hxin rfl ⟨e, he⟩ z (hbefore j z hj hzt) hzt
    omega
  · have htake : x ∈ u.log.take c := by
      by_contra hcon
      have hci : c ≤ i := by
        by_contra hlt
        exact hcon (List.mem_of_getElem? (by rw [List.getElem?_take_of_lt (show i < c by omega)]; exact hi))
      rcases hge.eq_or_lt with heq | hgt
      · subst heq
        have hget := prefix_get hm (i := i) (x := x) (by
          rw [List.getElem?_take_of_lt (Nat.lt_succ_self i)]; exact hi')
        have h1 := hcl e (mem_entries.2 ⟨x, mem_drop_iff.2 ⟨i, hci, hget⟩, he⟩)
        have h2 := hC.clocked x.term e (mem_entries.2 ⟨x, hxin, he⟩)
        omega
      · -- the leader's own record is after `x`, and it knows that one
        obtain ⟨j, hj⟩ := List.mem_iff_getElem?.1 hwm
        have hjc : j < c := by
          have := (List.getElem?_eq_some_iff.1 hj).1
          rw [List.length_take] at this; omega
        have hj' := prefix_get hC.live (prefix_get (List.take_prefix _ _) hj)
        obtain ⟨hjl, hje⟩ := List.getElem?_eq_some_iff.1 hj'
        obtain ⟨hil, hie⟩ := List.getElem?_eq_some_iff.1 hi'
        have := (List.pairwise_iff_getElem.1 hsort j i hjl hil (by omega)).1
        rw [hje, hie] at this
        omega
    exact ⟨mem_entries.2 ⟨x, htake, he⟩, hC.clocked t e (mem_entries.2 ⟨x, hpre.subset htake, he⟩)⟩

/-! ## Without the rules -/

/-- Term `0`'s leader opens, its clock reaches `5`, and it serves a read of key `1` at `5`. Another is elected, whose
clock is at `1`; it opens, and commits a write to key `1` at `2`. -/
def leaseSteps : List Step :=
  [.lease 0 9, .commit 1, .tick 0 5, .read 0 1 (.key 1) 5,
   .elect 0 1 1, .lease 1 9, .commit 2, .propose 1 2 ⟨0, 0, 0, 0, [1], []⟩, .commit 3]

/-- Where `leaseSteps` leads if leaders take no notice of leases. -/
def leaseEnd : St := run { lease := false } St.init leaseSteps

theorem lease_facts :
    leaseEnd.served = [⟨.key 1, 5, []⟩] ∧ entries leaseEnd.log = [⟨0, 0, 0, 2, [1], []⟩] := by
  decide +kernel

/-- **The lease is needed.** Without it a new leader whose clock is behind commits beneath a read the old one served. -/
theorem no_lease_breaks_read :
    ∃ u, Reach { lease := false } u ∧ ∃ sv ∈ u.served, sv.result ≠ visible (entries u.log) sv.item sv.ts := by
  obtain ⟨hs, hl⟩ := lease_facts
  refine ⟨leaseEnd, reach_run .init leaseSteps, ⟨.key 1, 5, []⟩, by simp [hs], ?_⟩
  rw [hl]
  decide

/-- With the lease kept, the same steps leave the read alone: the new leader has not waited, so it refuses the
commit. -/
theorem lease_refuses : entries (run {} St.init leaseSteps).log = [] := by
  decide +kernel

/-- Term `0`'s leader opens and proposes a commit with key `7`, which reaches the next leader but is not known to be
committed. The commit is resent to the new leader before it has a record of its own committed. -/
def earlySteps : List Step :=
  [.lease 0 0, .commit 1, .propose 0 1 ⟨0, 7, 0, 0, [1], []⟩,
   .elect 0 2 5, .propose 1 1 ⟨0, 7, 0, 0, [1], []⟩, .commit 3]

/-- Where `earlySteps` leads if a new leader does not wait. -/
def earlyEnd : St := run { waitOwn := false } St.init earlySteps

theorem early_facts : (entries earlyEnd.log).map Entry.idem = [7, 7] := by
  decide +kernel

/-- **A new leader must apply what it inherited before it decides.** Otherwise a commit resent to it is applied
twice. -/
theorem early_decide_twice :
    ∃ u, Reach { waitOwn := false } u ∧ ¬ ((entries u.log).map Entry.idem).Nodup := by
  refine ⟨earlyEnd, reach_run .init earlySteps, ?_⟩
  rw [early_facts]
  decide

/-- A failover as it should go. Term `0`'s leader commits key `7` at `6`, and serves a read at `6` under a lease until
`9`. Another is elected with its clock at `4`, which its log takes to `6`; it opens, and refuses a commit until its
clock is past the lease. Key `7`, resent, is not applied again; key `8` commits at `11`. The old leader, still running, reads
at `9` under its old lease, and the new one reads at `11`. -/
def goodSteps : List Step :=
  [.lease 0 9, .commit 1, .tick 0 5, .propose 0 1 ⟨0, 7, 0, 0, [1], []⟩, .commit 2, .read 0 2 (.key 1) 6,
   .elect 0 2 4, .lease 1 20, .commit 3, .propose 1 3 ⟨0, 8, 0, 0, [1], []⟩, .tick 1 4,
   .propose 1 3 ⟨0, 7, 0, 0, [1], []⟩, .propose 1 3 ⟨0, 8, 0, 0, [1], []⟩, .commit 4,
   .tick 0 3, .read 0 2 (.key 1) 9, .read 1 4 (.key 1) 11]

/-- **The rules let a failover happen**, so the theorems are not about nothing. -/
theorem failover_goes_through :
    (entries (run {} St.init goodSteps).log).map (fun e => (e.idem, e.ts)) = [(7, 6), (8, 11)] ∧
    (run {} St.init goodSteps).served.map (fun sv => (sv.ts, sv.result)) =
      [(11, [(1, 6), (1, 11)]), (9, [(1, 6)]), (6, [(1, 6)])] := by
  decide +kernel

end Knowledge.Failover
