import KnowledgeProofs.Copies

/-!
# Knowledge engine: moving a unit that has copies

`KnowledgeProofs/Copies.lean` has one owner and its copies; `KnowledgeProofs/Handoff.lean` moves a unit between
owners with no copies. This file puts them together: a unit whose stream of commits and closed timestamps goes to
copies, and whose ownership moves (architecture.md §11.1.1, §11.1.4).

Every node can be the owner and is also a copy: it has received some prefix of the unit's stream and serves
reads at or below the closed timestamp it has received. The owner stamps a commit at
`max (clock + λ + 1) (H + 1)`, above its lead and the handoff timestamp `H`, and closes up to `clock + λ`. A
handoff to a new owner at `H` is refused unless `H` is at or above the previous handoff timestamp, every commit in
the stream, and the owner's closed timestamp (`Opts.keepClosed`).

The last condition is new. Reads served by copies are not in the owner's timestamp cache: the closed timestamp
is what protects them. An owner with a lead closes ahead of its own clock, and a new owner whose clock is
behind would stamp its first commit at its own `clock + λ + 1`, beneath reads copies served under the old
owner's promise (`forget_closed_breaks_read`). Clocks need no bound for any of this.

Owner-side reads and idempotency are as in `Handoff.lean` and left out here.

## What is proved

* `copy_read_exact`: every read served by any copy, under any owner, returned exactly what the unit's log now
  holds at its timestamp, across any number of handoffs. Needs `keepClosed`.
* `copies_agree`: so two copies never disagree.
* `forget_closed_breaks_read`: without `keepClosed`, a handoff below the old owner's closed timestamp lets the
  new owner commit beneath a read a copy already served.
-/

namespace Knowledge.Moving

open Knowledge.Copies (Msg entries closedOf closedOf_append closedOf_take_le entries_append visible_append
  visible_nil_of_lt after_close_snoc)

/-- The parameters. -/
structure Opts where
  /-- The lead `λ`. -/
  lead : ℕ
  /-- A handoff timestamp must be at or above the owner's closed timestamp. -/
  keepClosed : Bool := true
  deriving DecidableEq, Repr

/-- A node: a possible owner, and a copy. -/
structure Node where
  clock : Ts
  /-- The closed timestamp it last published while it owned the unit. -/
  closed : Ts
  /-- How much of the unit's stream it has received. -/
  pos : ℕ
  /-- The reads it served as a copy. -/
  served : List Served
  deriving DecidableEq, Repr

/-- The unit and the nodes. -/
structure UState where
  owner : ℕ
  /-- The last handoff timestamp, or `0`. -/
  floor : Ts
  /-- The unit's stream of commits and closed timestamps, across all its owners. -/
  stream : List Msg
  node : ℕ → Node

/-- Node `0` owns the unit; nothing has happened. -/
def UState.init : UState := ⟨0, 0, [], fun _ => ⟨0, 0, 0, []⟩⟩

def UState.own (u : UState) : Node := u.node u.owner

def UState.upd (u : UState) (i : ℕ) (c : Node) : UState := { u with node := Function.update u.node i c }

/-- What node `i` has received. -/
def UState.received (u : UState) (i : ℕ) : List Msg := u.stream.take (u.node i).pos

/-- The timestamp the owner gives a commit: above its lead and above the handoff timestamp. -/
def stamp (o : Opts) (u : UState) : Ts := max (u.own.clock + o.lead + 1) (u.floor + 1)

/-- The closed timestamp `close c` publishes. -/
def closeTo (o : Opts) (n : Node) (c : Ts) : Ts := max n.closed (min c (n.clock + o.lead))

/-- Whether the owner may hand the unit on at `H`. -/
def Allowed (o : Opts) (u : UState) (H : Ts) : Prop :=
  u.floor ≤ H ∧ (∀ e ∈ entries u.stream, e.ts ≤ H) ∧ (o.keepClosed = true → u.own.closed ≤ H)

instance (o : Opts) (u : UState) (H : Ts) : Decidable (Allowed o u H) := by unfold Allowed; infer_instance

/-- What can happen. -/
inductive Step where
  | tick (i : ℕ) (d : ℕ)
  /-- The owner commits `e`, stamped by `stamp`. -/
  | commit (e : Entry)
  /-- The owner closes toward `c`, as far as its lead allows. -/
  | close (c : Ts)
  /-- Node `i` receives the next message. -/
  | deliver (i : ℕ)
  /-- A read of `r` at `T` arrives at node `i`, as a copy. -/
  | read (i : ℕ) (r : ReadItem) (T : Ts)
  /-- The owner hands the unit to node `j` at `H`. -/
  | handoff (j : ℕ) (H : Ts)

def exec (o : Opts) : Step → UState → UState
  | .tick i d, u => u.upd i { u.node i with clock := (u.node i).clock + d }
  | .commit e, u => { u with stream := u.stream ++ [.entry { e with ts := stamp o u }] }
  | .close c, u =>
    { u.upd u.owner { u.own with closed := closeTo o u.own c } with
      stream := u.stream ++ [.close (closeTo o u.own c)] }
  | .deliver i, u => u.upd i { u.node i with pos := min ((u.node i).pos + 1) u.stream.length }
  | .read i r T, u =>
    if T ≤ closedOf (u.received i) then
      u.upd i { u.node i with served := ⟨r, T, visible (entries (u.received i)) r T⟩ :: (u.node i).served }
    else u
  | .handoff j H, u => if Allowed o u H then { u with owner := j, floor := H } else u

def run (o : Opts) (u : UState) (as : List Step) : UState := as.foldl (fun u a => exec o a u) u

inductive Reach (o : Opts) : UState → Prop
  | init : Reach o UState.init
  | step {u : UState} (a : Step) : Reach o u → Reach o (exec o a u)

theorem reach_run {o : Opts} {u : UState} (h : Reach o u) (as : List Step) : Reach o (run o u as) := by
  induction as generalizing u with
  | nil => exact h
  | cons a as ih => exact ih (.step a h)

theorem upd_node (u : UState) (i j : ℕ) (c : Node) : (u.upd i c).node j = if j = i then c else u.node j := by
  simp [UState.upd, Function.update_apply]

theorem own_upd_self (u : UState) (c : Node) : (u.upd u.owner c).own = c := by
  change (u.upd u.owner c).node u.owner = c
  rw [upd_node, if_pos rfl]

/-- Changing a node without changing its closed timestamp leaves the owner's closed timestamp alone. -/
theorem own_closed_upd {u : UState} {i : ℕ} {c : Node} (hc : c.closed = (u.node i).closed) :
    (u.upd i c).own.closed = u.own.closed := by
  change ((u.upd i c).node u.owner).closed = (u.node u.owner).closed
  rw [upd_node]
  split
  · next h => subst h; exact hc
  · rfl

/-! ## The invariant -/

structure Inv (o : Opts) (u : UState) : Prop where
  /-- No node ever closed beyond its lead. -/
  closed_le : ∀ i, (u.node i).closed ≤ (u.node i).clock + o.lead
  /-- Every closed timestamp in the stream is covered by the handoff timestamp or the owner's own. -/
  stream_le : closedOf u.stream ≤ max u.floor u.own.closed
  /-- Every commit is above every closed timestamp sent before it. -/
  after_close : ∀ k, ∀ e ∈ entries (u.stream.drop k), closedOf (u.stream.take k) < e.ts
  /-- Every read any copy served is covered by a closed timestamp and returned what the log holds. -/
  served : ∀ i, ∀ sv ∈ (u.node i).served,
    sv.ts ≤ closedOf u.stream ∧ sv.result = visible (entries u.stream) sv.item sv.ts

theorem inv_init (o : Opts) : Inv o UState.init where
  closed_le := fun _ => Nat.zero_le _
  stream_le := Nat.zero_le _
  after_close := by simp [UState.init, entries]
  served := by simp [UState.init]

theorem read_result {o : Opts} {u : UState} (h : Inv o u) {p : ℕ} {r : ReadItem} {T : Ts}
    (hT : T ≤ closedOf (u.stream.take p)) :
    visible (entries (u.stream.take p)) r T = visible (entries u.stream) r T := by
  conv_rhs => rw [← List.take_append_drop p u.stream]
  rw [entries_append, visible_append,
    visible_nil_of_lt (l := entries (u.stream.drop p)) (fun e he => lt_of_le_of_lt hT (h.after_close p e he)),
    List.append_nil]

/-- Changing a node's clock or position keeps the invariant, given its closed timestamp only grows less than
its clock. -/
theorem inv_upd {o : Opts} {u : UState} (h : Inv o u) {i : ℕ} {c : Node} (hcl : c.closed = (u.node i).closed)
    (hck : (u.node i).clock ≤ c.clock) (hs : c.served = (u.node i).served) : Inv o (u.upd i c) := by
  refine ⟨fun j => ?_, ?_, h.after_close, fun j sv hsv => ?_⟩
  · rw [upd_node]
    split
    · next hj => subst hj; have := h.closed_le j; omega
    · exact h.closed_le j
  · change closedOf u.stream ≤ max u.floor (u.upd i c).own.closed
    rw [own_closed_upd hcl]
    exact h.stream_le
  · rw [upd_node] at hsv
    split at hsv
    · next hj => subst hj; exact h.served j sv (hs ▸ hsv)
    · exact h.served j sv hsv

theorem inv_exec {o : Opts} (hk : o.keepClosed = true) {u : UState} (h : Inv o u) (a : Step) :
    Inv o (exec o a u) := by
  cases a with
  | tick i d => exact inv_upd h rfl (Nat.le_add_right _ _) rfl
  | deliver i => exact inv_upd h rfl le_rfl rfl
  | commit e =>
    change Inv o { u with stream := u.stream ++ [.entry { e with ts := stamp o u }] }
    have hgt : max u.floor u.own.closed < stamp o u := by
      have := h.closed_le u.owner
      unfold stamp UState.own at *
      omega
    have hnew : ∀ e' ∈ entries [Msg.entry { e with ts := stamp o u }], closedOf u.stream < e'.ts := by
      intro e' he'
      have : entries [Msg.entry { e with ts := stamp o u }] = [{ e with ts := stamp o u }] := rfl
      rw [this, List.mem_singleton] at he'
      subst he'
      exact lt_of_le_of_lt h.stream_le hgt
    have hcl : closedOf (u.stream ++ [Msg.entry { e with ts := stamp o u }]) = closedOf u.stream := by
      rw [closedOf_append]; simp [closedOf]
    refine ⟨h.closed_le, ?_, after_close_snoc h.after_close hnew, fun j sv hsv => ?_⟩
    · change closedOf (u.stream ++ _) ≤ _
      rw [hcl]; exact h.stream_le
    · have ⟨hle, hres⟩ := h.served j sv hsv
      refine ⟨?_, ?_⟩
      · change sv.ts ≤ closedOf (u.stream ++ _); rw [hcl]; exact hle
      · change sv.result = visible (entries (u.stream ++ _)) sv.item sv.ts
        rw [entries_append, visible_append,
          visible_nil_of_lt (l := entries [Msg.entry { e with ts := stamp o u }])
            (fun e' he' => lt_of_le_of_lt hle (hnew e' he')),
          List.append_nil]
        exact hres
  | close c =>
    change Inv o { u.upd u.owner { u.own with closed := closeTo o u.own c } with
      stream := u.stream ++ [.close (closeTo o u.own c)] }
    have hc : u.own.closed ≤ closeTo o u.own c := le_max_left _ _
    have hnone : entries [Msg.close (closeTo o u.own c)] = [] := rfl
    have hcl : closedOf (u.stream ++ [Msg.close (closeTo o u.own c)]) =
        max (closedOf u.stream) (closeTo o u.own c) := by
      rw [closedOf_append]; simp [closedOf]
    refine ⟨fun j => ?_, ?_, after_close_snoc h.after_close (fun e' he' => by rw [hnone] at he'; simp at he'),
      fun j sv hsv => ?_⟩
    · change ((u.upd u.owner _).node j).closed ≤ ((u.upd u.owner _).node j).clock + o.lead
      rw [upd_node]
      split
      · next hj =>
        subst hj
        exact max_le (h.closed_le _) (min_le_right _ _)
      · exact h.closed_le j
    · change closedOf (u.stream ++ _) ≤ max u.floor (u.upd u.owner _).own.closed
      rw [hcl, own_upd_self]
      exact max_le (h.stream_le.trans (max_le_max le_rfl hc)) (le_max_right _ _)
    · change sv ∈ ((u.upd u.owner _).node j).served at hsv
      rw [upd_node] at hsv
      have hsv' : sv ∈ (u.node j).served := by
        split at hsv
        · next hj => subst hj; exact hsv
        · exact hsv
      have ⟨hle, hres⟩ := h.served j sv hsv'
      refine ⟨?_, ?_⟩
      · change sv.ts ≤ closedOf (u.stream ++ _); rw [hcl]; exact le_max_of_le_left hle
      · change sv.result = visible (entries (u.stream ++ _)) sv.item sv.ts
        rw [entries_append, hnone, List.append_nil]
        exact hres
  | read i r T =>
    change Inv o (if T ≤ closedOf (u.received i) then _ else u)
    split
    · next hT =>
      refine ⟨fun j => ?_, ?_, h.after_close, fun j sv hsv => ?_⟩
      · rw [upd_node]; split
        · next hj => subst hj; exact h.closed_le j
        · exact h.closed_le j
      · change closedOf u.stream ≤ max u.floor ((u.upd i _).node u.owner).closed
        rw [upd_node]
        split
        · next hj => subst hj; exact h.stream_le
        · exact h.stream_le
      · rw [upd_node] at hsv
        split at hsv
        · next hj =>
          subst hj
          rcases List.mem_cons.1 hsv with rfl | hsv
          · exact ⟨hT.trans (closedOf_take_le _ _), read_result h hT⟩
          · exact h.served _ sv hsv
        · exact h.served j sv hsv
    · exact h
  | handoff j H =>
    change Inv o (if Allowed o u H then _ else u)
    split
    · next ha =>
      refine ⟨h.closed_le, ?_, h.after_close, h.served⟩
      change closedOf u.stream ≤ max H (u.node j).closed
      exact le_max_of_le_left (h.stream_le.trans (max_le ha.1 (ha.2.2 hk)))
    · exact h

theorem inv {o : Opts} (hk : o.keepClosed = true) {u : UState} (h : Reach o u) : Inv o u := by
  induction h with
  | init => exact inv_init o
  | step a _ ih => exact inv_exec hk ih a

/-- **Copies' reads survive handoffs.** Every read served by any copy, under any owner, returned exactly the
versions the unit's log now holds at its timestamp. -/
theorem copy_read_exact {o : Opts} (hk : o.keepClosed = true) {u : UState} (h : Reach o u) {i : ℕ}
    {sv : Served} (hsv : sv ∈ (u.node i).served) : sv.result = visible (entries u.stream) sv.item sv.ts :=
  ((inv hk h).served i sv hsv).2

/-- **Copies agree across handoffs.** -/
theorem copies_agree {o : Opts} (hk : o.keepClosed = true) {u : UState} (h : Reach o u) {i j : ℕ}
    {sv sv' : Served} (hsv : sv ∈ (u.node i).served) (hsv' : sv' ∈ (u.node j).served)
    (hi : sv.item = sv'.item) (ht : sv.ts = sv'.ts) : sv.result = sv'.result := by
  rw [copy_read_exact hk h hsv, copy_read_exact hk h hsv', hi, ht]

/-! ## Without `keepClosed` -/

/-- Lead `5`. Node `0` owns the unit and its clock reaches `2`; it closes at `7`; node `2` receives that and
serves a read of key `1` at `7`. Node `0` hands the unit to node `1`, whose clock is still `0`, at `0`; node `1`
commits a write to key `1`, stamped `0 + 5 + 1 = 6`. -/
def closedSteps : List Step :=
  [.tick 0 2, .close 100, .deliver 2, .read 2 (.key 1) 7, .handoff 1 0, .commit ⟨0, 0, 0, 0, [1], []⟩]

def closedEnd : UState := run { lead := 5, keepClosed := false } UState.init closedSteps

theorem closed_facts :
    (closedEnd.node 2).served = [⟨.key 1, 7, []⟩] ∧
      closedEnd.stream = [.close 7, .entry ⟨0, 0, 0, 6, [1], []⟩] := by
  decide +kernel

/-- **A handoff must not fall below the closed timestamp.** Without `keepClosed`, the new owner's first commit
lands beneath a read a copy served under the old owner's promise. -/
theorem forget_closed_breaks_read :
    ∃ u, Reach { lead := 5, keepClosed := false } u ∧
      ∃ sv ∈ (u.node 2).served, sv.result ≠ visible (entries u.stream) sv.item sv.ts := by
  obtain ⟨hs, hst⟩ := closed_facts
  refine ⟨closedEnd, reach_run .init closedSteps, ⟨.key 1, 7, []⟩, by simp [hs], ?_⟩
  rw [hst]
  decide

end Knowledge.Moving
