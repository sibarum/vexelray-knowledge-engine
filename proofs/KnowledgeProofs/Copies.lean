import KnowledgeProofs.Safety

/-!
# Knowledge engine: copies and leading closed timestamps

architecture.md §11.1 makes replication one mechanism with a knob. An owner holds a placement unit and
decides its commits; copies consume the owner's log and serve reads. The owner publishes a **closed
timestamp**, a promise that no commit at or below it will appear, and a copy serves a read at `T` only once
it has received a closed timestamp at or above `T`. How far the closed timestamp sits from the owner's clock
is the visibility knob. With a **lead** `λ`, the owner stamps every commit at `clock + λ + 1` and may close up
to `clock + λ`, so copies can serve reads at the present without asking it.

This file models one owner and `n` copies:

* The owner sends its copies one ordered stream of messages: commits and closed timestamps. A copy has
  received some prefix of it. Delivery can stall for any copy for any time, which covers a partition.
* Every node has its own clock. A tick that would put a copy more than `maxOffset` from the owner does not
  happen: architecture.md §6.2 has a node that exceeds the bound stop serving rather than misorder.
* A commit is **acknowledged** once the owner's clock has passed its timestamp plus `maxOffset`: commit wait.

The sequencer's decisions are abstracted: a commit is just appended, stamped. What matters here is its
timestamp rule, and conflicts are `KnowledgeProofs/Model.lean`'s business.

## What is proved

* `copy_read_exact`: a read served at any copy returned exactly the versions the owner's log holds at its
  timestamp, in every later state. So copies never disagree (`copies_agree`), and nothing ever appears
  beneath a served read. This holds for any lead, including none, and however far a copy lags.
* `read_sees`: a read served at a copy at or above a commit's timestamp sees that commit.
* `ack_clock`: once a commit is acknowledged, every copy's clock is at or above its timestamp in every later
  state, so a read at a copy's present time is at or above it, and by `read_sees` sees it if served.
* `present_read_local`: with a lead of at least `maxOffset`, a copy that has received the owner's latest
  closed timestamp can serve a read at its own present time at once.
* `no_wait_misses`: acknowledging a commit when the owner's clock reaches its timestamp, without the extra
  `maxOffset`, lets a read that starts after the acknowledgement miss it.

## Not covered

* Copies of part of a stream (filtered to some units), and several owners.
* Clocks are within `maxOffset` of the owner by assumption; `KnowledgeProofs/ClockSync.lean` is where such
  bounds come from, and the two are not linked formally yet.
* Durability: a copy here applies what it receives; quorums are not modelled.
-/

namespace Knowledge.Copies

/-- What the owner sends its copies, in order: a commit, or a closed timestamp. -/
inductive Msg where
  | entry (e : Entry)
  | close (c : Ts)
  deriving DecidableEq, Repr

/-- The commit a message carries, if any. -/
def Msg.entry? : Msg → Option Entry
  | .entry e => some e
  | .close _ => none

/-- The commits in a stream, in order. -/
def entries (l : List Msg) : List Entry := l.filterMap Msg.entry?

/-- The highest closed timestamp in a stream, or `0`. -/
def closedOf : List Msg → Ts
  | [] => 0
  | .entry _ :: l => closedOf l
  | .close c :: l => max c (closedOf l)

/-- The parameters. -/
structure Repl where
  /-- The number of copies. -/
  n : ℕ
  /-- The lead `λ`: commits are stamped at `clock + λ + 1`, and the owner may close up to `clock + λ`. -/
  lead : ℕ
  /-- The bound on every copy's clock offset from the owner's. -/
  maxOffset : ℕ
  deriving DecidableEq, Repr

/-- The owner of the unit. -/
structure Owner where
  clock : Ts
  /-- Everything sent to the copies, in order. Its commits are the owner's log. -/
  stream : List Msg
  /-- The closed timestamp: no commit at or below it will be sent. -/
  closed : Ts
  deriving DecidableEq, Repr

/-- A copy. -/
structure Copy where
  clock : Ts
  /-- How much of the owner's stream it has received and applied. -/
  pos : ℕ
  /-- The reads it has served. -/
  served : List Served
  deriving DecidableEq, Repr

/-- The owner and its copies. -/
structure Net (cfg : Repl) where
  owner : Owner
  copy : Fin cfg.n → Copy

variable {cfg : Repl}

/-- Nothing sent, nothing read, every clock at `0`. -/
def Net.init (cfg : Repl) : Net cfg := ⟨⟨0, [], 0⟩, fun _ => ⟨0, 0, []⟩⟩

/-- What copy `i` has received. -/
def Net.received (s : Net cfg) (i : Fin cfg.n) : List Msg := s.owner.stream.take (s.copy i).pos

/-- Every copy's clock is within `maxOffset` of the owner's. -/
def Synced (s : Net cfg) : Prop :=
  ∀ i, s.owner.clock ≤ (s.copy i).clock + cfg.maxOffset ∧ (s.copy i).clock ≤ s.owner.clock + cfg.maxOffset

instance : DecidablePred (Synced (cfg := cfg)) := fun s => by unfold Synced; infer_instance

/-- A copy may serve a read at `T` once it has received a closed timestamp at or above `T`. -/
def canRead (s : Net cfg) (i : Fin cfg.n) (T : Ts) : Prop := T ≤ closedOf (s.received i)

/-- The timestamp the owner gives a commit. -/
def stamp (cfg : Repl) (o : Owner) : Ts := o.clock + cfg.lead + 1

/-- A commit is acknowledged once the owner's clock has passed its timestamp by `maxOffset`. -/
def Acked (cfg : Repl) (s : Net cfg) (e : Entry) : Prop :=
  e ∈ entries s.owner.stream ∧ e.ts + cfg.maxOffset ≤ s.owner.clock

/-- What can happen. -/
inductive Act (cfg : Repl) where
  /-- The owner's clock advances. -/
  | tickOwner (d : ℕ)
  /-- A copy's clock advances. -/
  | tickCopy (i : Fin cfg.n) (d : ℕ)
  /-- The owner commits `e`, stamped by `stamp`, and sends it. -/
  | commit (e : Entry)
  /-- The owner closes at `c`, or as far toward it as its lead allows, and sends that. -/
  | close (c : Ts)
  /-- Copy `i` receives the next message. -/
  | deliver (i : Fin cfg.n)
  /-- A read of `r` at `T` arrives at copy `i`. -/
  | read (i : Fin cfg.n) (r : ReadItem) (T : Ts)

/-- Keep a tick only if every copy stays within `maxOffset` of the owner. -/
def guard (s s' : Net cfg) : Net cfg := if Synced s' then s' else s

/-- Change copy `i`. -/
def Net.upd (s : Net cfg) (i : Fin cfg.n) (c : Copy) : Net cfg := { s with copy := Function.update s.copy i c }

/-- The closed timestamp `close c` sends. -/
def closeTo (cfg : Repl) (o : Owner) (c : Ts) : Ts := max o.closed (min c (o.clock + cfg.lead))

/-- The effect of one action. -/
def exec : Act cfg → Net cfg → Net cfg
  | .tickOwner d, s => guard s { s with owner := { s.owner with clock := s.owner.clock + d } }
  | .tickCopy i d, s => guard s (s.upd i { s.copy i with clock := (s.copy i).clock + d })
  | .commit e, s =>
    { s with owner := { s.owner with stream := s.owner.stream ++ [.entry { e with ts := stamp cfg s.owner }] } }
  | .close c, s =>
    { s with owner := { s.owner with closed := closeTo cfg s.owner c,
                                     stream := s.owner.stream ++ [.close (closeTo cfg s.owner c)] } }
  | .deliver i, s => s.upd i { s.copy i with pos := min ((s.copy i).pos + 1) s.owner.stream.length }
  | .read i r T, s =>
    if T ≤ closedOf (s.received i) then
      s.upd i { s.copy i with served := ⟨r, T, visible (entries (s.received i)) r T⟩ :: (s.copy i).served }
    else s

/-- The effect of a sequence of actions. -/
def run (s : Net cfg) (as : List (Act cfg)) : Net cfg := as.foldl (fun s a => exec a s) s

/-- The states some execution reaches. -/
inductive Reach (cfg : Repl) : Net cfg → Prop
  | init : Reach cfg (Net.init cfg)
  | step {s : Net cfg} (a : Act cfg) : Reach cfg s → Reach cfg (exec a s)

/-! ## Streams -/

theorem entries_append (a b : List Msg) : entries (a ++ b) = entries a ++ entries b := by
  simp [entries, List.filterMap_append]

theorem closedOf_append (a b : List Msg) : closedOf (a ++ b) = max (closedOf a) (closedOf b) := by
  induction a with
  | nil => simp [closedOf]
  | cons m a ih =>
    cases m with
    | entry e => simp [closedOf, ih]
    | close c => simp [closedOf, ih, max_assoc]

theorem closedOf_take_le (l : List Msg) (k : ℕ) : closedOf (l.take k) ≤ closedOf l := by
  conv_rhs => rw [← List.take_append_drop k l]
  rw [closedOf_append]
  exact le_max_left _ _

theorem visible_append (a b : List Entry) (r : ReadItem) (T : Ts) :
    visible (a ++ b) r T = visible a r T ++ visible b r T := by
  simp [visible, List.flatMap_append]

/-- A read below every commit of `l` sees nothing of it. -/
theorem visible_nil_of_lt {l : List Entry} {r : ReadItem} {T : Ts} (h : ∀ e ∈ l, T < e.ts) :
    visible l r T = [] :=
  visible_eq_nil fun e he _ _ _ => h e he

/-! ## What every execution keeps -/

/-- The invariant. -/
structure Inv (s : Net cfg) : Prop where
  /-- The owner never closes beyond its lead. -/
  closed_le : s.owner.closed ≤ s.owner.clock + cfg.lead
  /-- Every closed timestamp sent is at or below the current one. -/
  stream_le : closedOf s.owner.stream ≤ s.owner.closed
  /-- Every commit sent after a closed timestamp is above it. -/
  after_close : ∀ k, ∀ e ∈ entries (s.owner.stream.drop k), closedOf (s.owner.stream.take k) < e.ts
  /-- Every served read is at or below the closed timestamp and returned what the log holds at it. -/
  served : ∀ i, ∀ sv ∈ (s.copy i).served,
    sv.ts ≤ s.owner.closed ∧ sv.result = visible (entries s.owner.stream) sv.item sv.ts
  /-- Clocks are within `maxOffset`. -/
  synced : Synced s

theorem inv_init : Inv (Net.init cfg) where
  closed_le := Nat.zero_le _
  stream_le := le_refl _
  after_close := by simp [Net.init, entries]
  served := by simp [Net.init]
  synced := by simp [Synced, Net.init]

/-- Appending one message: how `take` and `drop` see it. -/
theorem take_drop_snoc (l : List Msg) (m : Msg) (k : ℕ) :
    ((l ++ [m]).take k = l.take k ∧ (l ++ [m]).drop k = l.drop k ++ [m]) ∨ (l ++ [m]).drop k = [] := by
  by_cases hk : k ≤ l.length
  · exact .inl ⟨List.take_append_of_le_length hk, List.drop_append_of_le_length hk⟩
  · exact .inr (List.drop_eq_nil_of_le (by simp only [List.length_append, List.length_singleton]; omega))

/-- Appending a message that carries no commit at or below any closed timestamp keeps `after_close`. -/
theorem after_close_snoc {l : List Msg} {m : Msg}
    (h : ∀ k, ∀ e ∈ entries (l.drop k), closedOf (l.take k) < e.ts)
    (hm : ∀ e ∈ entries [m], closedOf l < e.ts) :
    ∀ k, ∀ e ∈ entries ((l ++ [m]).drop k), closedOf ((l ++ [m]).take k) < e.ts := by
  intro k e he
  rcases take_drop_snoc l m k with ⟨ht, hd⟩ | hd
  · rw [hd, entries_append] at he
    rw [ht]
    rcases List.mem_append.1 he with he | he
    · exact h k e he
    · exact lt_of_le_of_lt (closedOf_take_le l k) (hm e he)
  · rw [hd] at he; simp [entries] at he

theorem upd_copy (s : Net cfg) (i j : Fin cfg.n) (c : Copy) :
    (s.upd i c).copy j = if j = i then c else s.copy j := by
  simp [Net.upd, Function.update_apply]

/-- A read at or below the closed timestamp a copy has received sees what the whole log shows. -/
theorem read_result {s : Net cfg} (h : Inv s) {p : ℕ} {r : ReadItem} {T : Ts}
    (hT : T ≤ closedOf (s.owner.stream.take p)) :
    visible (entries (s.owner.stream.take p)) r T = visible (entries s.owner.stream) r T := by
  conv_rhs => rw [← List.take_append_drop p s.owner.stream]
  rw [entries_append, visible_append,
    visible_nil_of_lt (l := entries (s.owner.stream.drop p)) (fun e he => lt_of_le_of_lt hT (h.after_close p e he)),
    List.append_nil]

/-- Changing a copy without changing its clock keeps the clocks synchronised. -/
theorem synced_upd {s : Net cfg} (h : Synced s) {i : Fin cfg.n} {c : Copy} (hc : (s.copy i).clock = c.clock) :
    Synced (s.upd i c) := by
  intro j
  rw [upd_copy]
  split
  · next hji => subst hji; rw [← hc]; exact h _
  · exact h j

/-- Changing a copy's clock or position, but not its reads, keeps the invariant if the clocks stay
synchronised. -/
theorem inv_upd {s : Net cfg} (h : Inv s) (i : Fin cfg.n) (c : Copy) (hs : (s.copy i).served = c.served)
    (hsync : Synced (s.upd i c)) : Inv (s.upd i c) := by
  refine { h with served := fun j sv hsv => ?_, synced := hsync }
  rw [upd_copy] at hsv
  split at hsv
  · next hji => subst hji; exact h.served _ sv (hs ▸ hsv)
  · exact h.served j sv hsv

theorem inv_exec {s : Net cfg} (h : Inv s) (a : Act cfg) : Inv (exec a s) := by
  cases a with
  | tickOwner d =>
    change Inv (guard s _)
    unfold guard
    split
    · next hs =>
      exact { h with
        closed_le := by
          have := h.closed_le
          change s.owner.closed ≤ s.owner.clock + d + cfg.lead
          omega
        synced := hs }
    · exact h
  | tickCopy i d =>
    change Inv (guard s (s.upd i _))
    unfold guard
    split
    · next hs => exact inv_upd h i { s.copy i with clock := (s.copy i).clock + d } rfl hs
    · exact h
  | commit e =>
    change Inv { s with owner := { s.owner with stream := s.owner.stream ++ [.entry { e with ts := stamp cfg s.owner }] } }
    have hgt : s.owner.closed < stamp cfg s.owner := by have := h.closed_le; unfold stamp; omega
    have hnew : ∀ e' ∈ entries [Msg.entry { e with ts := stamp cfg s.owner }], s.owner.closed < e'.ts := by
      intro e' he'
      simp only [entries, Msg.entry?, List.filterMap_cons, List.filterMap_nil, List.mem_singleton] at he'
      subst he'
      exact hgt
    refine ⟨h.closed_le, ?_, after_close_snoc h.after_close fun e' he' => ?_, fun j sv hsv => ?_, h.synced⟩
    · change closedOf (s.owner.stream ++ _) ≤ s.owner.closed
      rw [closedOf_append]
      exact max_le h.stream_le (by simp [closedOf])
    · exact lt_of_le_of_lt h.stream_le (hnew e' he')
    · have ⟨hle, hres⟩ := h.served j sv hsv
      refine ⟨hle, ?_⟩
      change sv.result = visible (entries (s.owner.stream ++ _)) sv.item sv.ts
      rw [entries_append, visible_append,
        visible_nil_of_lt (l := entries [Msg.entry { e with ts := stamp cfg s.owner }])
          (fun e' he' => lt_of_le_of_lt hle (hnew e' he')),
        List.append_nil]
      exact hres
  | close c =>
    change Inv { s with
      owner := { s.owner with
        closed := closeTo cfg s.owner c
        stream := s.owner.stream ++ [.close (closeTo cfg s.owner c)] } }
    have hc : s.owner.closed ≤ closeTo cfg s.owner c := le_max_left _ _
    have hnone : entries [Msg.close (closeTo cfg s.owner c)] = [] := rfl
    refine ⟨?_, ?_, after_close_snoc h.after_close fun e' he' => ?_, fun j sv hsv => ?_, h.synced⟩
    · change closeTo cfg s.owner c ≤ s.owner.clock + cfg.lead
      exact max_le h.closed_le (min_le_right _ _)
    · change closedOf (s.owner.stream ++ _) ≤ closeTo cfg s.owner c
      rw [closedOf_append]
      exact max_le (h.stream_le.trans hc) (by simp [closedOf])
    · rw [hnone] at he'; simp at he'
    · have ⟨hle, hres⟩ := h.served j sv hsv
      refine ⟨hle.trans hc, ?_⟩
      change sv.result = visible (entries (s.owner.stream ++ _)) sv.item sv.ts
      rw [entries_append, hnone, List.append_nil]
      exact hres
  | deliver i =>
    change Inv (s.upd i _)
    exact inv_upd h i { s.copy i with pos := min ((s.copy i).pos + 1) s.owner.stream.length } rfl
      (synced_upd h.synced rfl)
  | read i r T =>
    change Inv (if T ≤ closedOf (s.received i) then _ else s)
    split
    · next hT =>
      refine { h with served := fun j sv hsv => ?_, synced := fun j => ?_ }
      · rw [upd_copy] at hsv
        change sv.ts ≤ s.owner.closed ∧ sv.result = visible (entries s.owner.stream) sv.item sv.ts
        split at hsv
        · next hji =>
          subst hji
          rcases List.mem_cons.1 hsv with rfl | hsv
          · exact ⟨(hT.trans (closedOf_take_le _ _)).trans h.stream_le, read_result h hT⟩
          · exact h.served _ sv hsv
        · exact h.served j sv hsv
      · rw [upd_copy]
        split
        · next hji => subst hji; exact h.synced _
        · exact h.synced j
    · exact h

theorem inv {s : Net cfg} (h : Reach cfg s) : Inv s := by
  induction h with
  | init => exact inv_init
  | step a _ ih => exact inv_exec ih a

theorem reach_run {s : Net cfg} (h : Reach cfg s) (as : List (Act cfg)) : Reach cfg (run s as) := by
  induction as generalizing s with
  | nil => exact h
  | cons a as ih => exact ih (.step a h)

/-! ## Reads at copies -/

/-- **A copy's reads are exact.** A read served at any copy returned exactly the versions the owner's log
holds at its timestamp, and this stays true in every later state. -/
theorem copy_read_exact {s : Net cfg} (h : Reach cfg s) {i : Fin cfg.n} {sv : Served}
    (hsv : sv ∈ (s.copy i).served) : sv.result = visible (entries s.owner.stream) sv.item sv.ts :=
  ((inv h).served i sv hsv).2

/-- **Copies agree.** Two reads of the same keys at the same timestamp, served at any two copies, returned
the same versions. -/
theorem copies_agree {s : Net cfg} (h : Reach cfg s) {i j : Fin cfg.n} {sv sv' : Served}
    (hsv : sv ∈ (s.copy i).served) (hsv' : sv' ∈ (s.copy j).served) (hi : sv.item = sv'.item)
    (ht : sv.ts = sv'.ts) : sv.result = sv'.result := by
  rw [copy_read_exact h hsv, copy_read_exact h hsv', hi, ht]

/-- **A read at or above a commit sees it.** -/
theorem read_sees {s : Net cfg} (h : Reach cfg s) {e : Entry} (he : e ∈ entries s.owner.stream)
    {i : Fin cfg.n} {sv : Served} (hsv : sv ∈ (s.copy i).served) (hT : e.ts ≤ sv.ts) {k : Key}
    (hk : k ∈ e.writes) (hc : sv.item.covers k = true) : (k, e.ts) ∈ sv.result := by
  rw [copy_read_exact h hsv]
  simp only [visible, List.mem_flatMap]
  exact ⟨e, he, by simp [versions, hT, hk, hc]⟩

/-! ## Commit wait -/

theorem copy_clock_mono (s : Net cfg) (a : Act cfg) (i : Fin cfg.n) :
    (s.copy i).clock ≤ ((exec a s).copy i).clock := by
  cases a with
  | tickOwner d =>
    change _ ≤ ((guard s _).copy i).clock
    unfold guard
    split <;> exact le_refl _
  | tickCopy j d =>
    change _ ≤ ((guard s (s.upd j _)).copy i).clock
    unfold guard
    split
    · rw [upd_copy]
      split
      · next hij => subst hij; exact Nat.le_add_right _ _
      · exact le_refl _
    · exact le_refl _
  | commit e => exact le_refl _
  | close c => exact le_refl _
  | deliver j =>
    change _ ≤ ((s.upd j _).copy i).clock
    rw [upd_copy]
    split
    · next hij => subst hij; exact le_refl _
    · exact le_refl _
  | read j r T =>
    change _ ≤ ((if T ≤ closedOf (s.received j) then _ else s).copy i).clock
    split
    · rw [upd_copy]
      split
      · next hij => subst hij; exact le_refl _
      · exact le_refl _
    · exact le_refl _

theorem copy_clock_mono_run (s : Net cfg) (as : List (Act cfg)) (i : Fin cfg.n) :
    (s.copy i).clock ≤ ((run s as).copy i).clock := by
  induction as generalizing s with
  | nil => exact le_refl _
  | cons a as ih => exact (copy_clock_mono s a i).trans (ih (exec a s))

/-- **Commit wait.** Once a commit is acknowledged, every copy's clock is at or above its timestamp, in
every later state. A read at a copy's present time is therefore at or above the commit, and if served it
sees it (`read_sees`). -/
theorem ack_clock {s : Net cfg} (h : Reach cfg s) {e : Entry} (ha : Acked cfg s e) (as : List (Act cfg))
    (i : Fin cfg.n) : e.ts ≤ ((run s as).copy i).clock := by
  have h1 := ((inv h).synced i).1
  have h2 := ha.2
  exact le_trans (show e.ts ≤ (s.copy i).clock by omega) (copy_clock_mono_run s as i)

/-- The commit stays in the log. -/
theorem entries_mono (s : Net cfg) (a : Act cfg) : entries s.owner.stream ⊆ entries (exec a s).owner.stream := by
  cases a with
  | tickOwner d =>
    change _ ⊆ entries (guard s _).owner.stream
    unfold guard
    split <;> exact fun _ h => h
  | tickCopy j d =>
    change _ ⊆ entries (guard s (s.upd j _)).owner.stream
    unfold guard
    split <;> exact fun _ h => h
  | commit e =>
    change _ ⊆ entries (s.owner.stream ++ _)
    rw [entries_append]
    exact List.subset_append_left _ _
  | close c =>
    change _ ⊆ entries (s.owner.stream ++ _)
    rw [entries_append]
    exact List.subset_append_left _ _
  | deliver j => exact fun _ h => h
  | read j r T =>
    change _ ⊆ entries (if T ≤ closedOf (s.received j) then _ else s).owner.stream
    split <;> exact fun _ h => h

theorem entries_mono_run (s : Net cfg) (as : List (Act cfg)) :
    entries s.owner.stream ⊆ entries (run s as).owner.stream := by
  induction as generalizing s with
  | nil => exact fun _ h => h
  | cons a as ih => exact fun _ hx => ih (exec a s) (entries_mono s a hx)

/-- **An acknowledged commit is seen everywhere.** After the acknowledgement, a read served at any copy at
that copy's present time sees the commit on every key it covers. -/
theorem acked_seen {s : Net cfg} (h : Reach cfg s) {e : Entry} (ha : Acked cfg s e) (as : List (Act cfg))
    {i : Fin cfg.n} {sv : Served} (hsv : sv ∈ ((run s as).copy i).served)
    (hT : ((run s as).copy i).clock ≤ sv.ts) {k : Key} (hk : k ∈ e.writes) (hc : sv.item.covers k = true) :
    (k, e.ts) ∈ sv.result :=
  read_sees (reach_run h as) (entries_mono_run s as ha.1) hsv ((ack_clock h ha as i).trans hT) hk hc

/-! ## The lead -/

/-- **Present-time reads are local.** With a lead of at least `maxOffset`, a copy that has received a
closed timestamp at the owner's current lead can serve a read at its own present time without waiting. -/
theorem present_read_local (hl : cfg.maxOffset ≤ cfg.lead) {s : Net cfg} (h : Reach cfg s) {i : Fin cfg.n}
    (hrecv : s.owner.clock + cfg.lead ≤ closedOf (s.received i)) : canRead s i (s.copy i).clock := by
  have := ((inv h).synced i).2
  unfold canRead
  omega

/-! ## Without commit wait -/

/-- One copy, lead `1`, `maxOffset` `2`. -/
abbrev tiny : Repl := ⟨1, 1, 2⟩

/-- A commit stamped `2`; the owner's clock reaches `2` with the copy's still at `0`; the owner closes at
`3` and the copy receives everything; the copy then reads key `5` at its present time, `0`. -/
def missActs : List (Act tiny) :=
  [.commit ⟨0, 0, 0, 0, [5], []⟩, .tickOwner 2, .close 3, .deliver 0, .deliver 0, .read 0 (.key 5) 0]

/-- Where `missActs` leads. -/
def missEnd : Net tiny := run (Net.init tiny) missActs

theorem miss_facts :
    missEnd.owner.stream = [.entry ⟨0, 0, 0, 2, [5], []⟩, .close 3] ∧ missEnd.owner.clock = 2 ∧
      (missEnd.copy 0).clock = 0 ∧ (missEnd.copy 0).served = [⟨.key 5, 0, []⟩] := by
  decide +kernel

/-- **Acknowledging at the timestamp is not enough.** The commit at `2` would be acknowledged when the
owner's clock reached `2`. After that, the copy serves a read at its own present time, `0`, which is within
`maxOffset` of the owner, and the read does not see the commit. Commit wait must add `maxOffset`. -/
theorem no_wait_misses :
    ∃ s, Reach tiny s ∧ ∃ e ∈ entries s.owner.stream, e.ts ≤ s.owner.clock ∧
      ∃ sv ∈ (s.copy 0).served, sv.ts = (s.copy 0).clock ∧ 5 ∈ e.writes ∧ sv.item.covers 5 = true ∧
        (5, e.ts) ∉ sv.result := by
  obtain ⟨hs, ho, hc, hv⟩ := miss_facts
  refine ⟨missEnd, reach_run .init missActs, ⟨0, 0, 0, 2, [5], []⟩, ?_, ?_, ⟨.key 5, 0, []⟩, ?_, ?_, ?_, ?_, ?_⟩
  · rw [hs]; simp [entries, Msg.entry?]
  · simp [ho]
  · simp [hv]
  · simp [hc]
  · simp
  · decide
  · simp

end Knowledge.Copies
