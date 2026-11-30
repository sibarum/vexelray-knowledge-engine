import KnowledgeProofs.Safety

/-!
# Knowledge engine: moving ownership of a unit

architecture.md §11.1.4. A placement unit has exactly one owner at a time, and its history is one log. To move
the unit, the owner closes it at a **handoff timestamp** `H` and stops accepting commits on it; the new owner
stamps every commit above `H` and takes over the old owner's idempotency entries.

This file models one unit and any number of nodes, each with its own clock, its own timestamp cache (the reads
it has served) and its own decided idempotency keys. Only the owner serves reads and commits; a commit that
reaches a node after it handed the unit on is refused, which here means it goes to the current owner. A handoff
names the new owner and `H`, and is refused unless `H` is

* at or above every commit in the unit's log,
* at or above every read the owner served on the unit, and
* at or above the unit's previous handoff timestamp (`Opts.keepFloor`).

The last condition is not in architecture.md §11.1.4's first wording, and it is needed: an owner that received
the unit and never committed or read could otherwise hand it on below reads an earlier owner served
(`forget_floor_breaks_read`).

The sequencer is abstracted to its timestamp rule, as in `KnowledgeProofs/Copies.lean`: a commit whose key the
owner has not seen is accepted and stamped above the owner's clock, the handoff timestamp, and the timestamp
cache of every key it writes. Conflicts are `KnowledgeProofs/Model.lean`'s business. Clocks need no bound here:
nothing in a handoff depends on them.

## What is proved

* `log_ordered`: timestamps strictly increase along the unit's log, across any number of handoffs, whatever the
  nodes' clocks. Under every option.
* `read_exact`: every read served by any owner, past or present, returned exactly the versions the log now holds
  at its timestamp, so a handoff never invalidates a read. Needs `keepFloor`.
* `no_double_commit`: no idempotency key is committed twice in the unit's log. Needs `moveSeen`.
* `forget_floor_breaks_read`, `forget_seen_commits_twice`: without either, the property fails.

## Not covered

* Idempotency entries never expire here; with a window, the guarantee is within the window, as on one node.
* Copies, several units, and the commit protocol's conflict checks. Commits still in flight at the old owner
  when it closes are not modelled: the old owner decides them, or refuses them, before it closes.
-/

namespace Knowledge.Handoff

/-- Which conditions of the handoff are enforced. -/
structure Opts where
  /-- The handoff timestamp must be at or above the previous one. -/
  keepFloor : Bool := true
  /-- The new owner takes over the old owner's idempotency entries. -/
  moveSeen : Bool := true
  deriving DecidableEq, Repr

/-- A node. -/
structure Node where
  clock : Ts
  /-- Reads it served on the unit while it owned it: its timestamp cache. -/
  served : List Served
  /-- Idempotency keys it has decided, or taken over. -/
  seen : List ℕ
  deriving DecidableEq, Repr

/-- The unit and the nodes. -/
structure UState where
  /-- The current owner. -/
  owner : ℕ
  /-- The last handoff timestamp, or `0`. -/
  floor : Ts
  /-- The unit's log, across all its owners. -/
  log : List Entry
  node : ℕ → Node

/-- Node `0` owns the unit; nothing has happened. -/
def UState.init : UState := ⟨0, 0, [], fun _ => ⟨0, [], []⟩⟩

/-- The owning node. -/
def UState.own (u : UState) : Node := u.node u.owner

/-- Change node `i`. -/
def UState.upd (u : UState) (i : ℕ) (c : Node) : UState := { u with node := Function.update u.node i c }

/-- The timestamp the owner gives a commit writing `ws`. -/
def stampAt (u : UState) (ws : List Key) : Ts :=
  max (u.own.clock + 1) (max (u.floor + 1) (cacheFloor u.own.served ws))

/-- Whether the owner may hand the unit on at `H`. -/
def Allowed (o : Opts) (u : UState) (H : Ts) : Prop :=
  (o.keepFloor = true → u.floor ≤ H) ∧ (∀ sv ∈ u.own.served, sv.ts ≤ H) ∧ (∀ e ∈ u.log, e.ts ≤ H)

instance (o : Opts) (u : UState) (H : Ts) : Decidable (Allowed o u H) := by unfold Allowed; infer_instance

/-- What can happen. -/
inductive Step where
  /-- Node `i`'s clock advances. -/
  | tick (i : ℕ) (d : ℕ)
  /-- A read of `r` at `T` arrives at the owner. -/
  | read (r : ReadItem) (T : Ts)
  /-- A commit arrives at the owner. Its `ts` is ignored; the owner stamps it. -/
  | commit (e : Entry)
  /-- The owner hands the unit to node `j` at `H`. -/
  | handoff (j : ℕ) (H : Ts)

/-- The effect of one step. -/
def exec (o : Opts) : Step → UState → UState
  | .tick i d, u => u.upd i { u.node i with clock := (u.node i).clock + d }
  | .read r T, u =>
    if T ≤ u.own.clock then u.upd u.owner { u.own with served := ⟨r, T, visible u.log r T⟩ :: u.own.served }
    else u
  | .commit e, u =>
    if e.idem ∈ u.own.seen then u
    else
      { u.upd u.owner { u.own with clock := max u.own.clock (stampAt u e.writes), seen := e.idem :: u.own.seen }
        with log := u.log ++ [{ e with ts := stampAt u e.writes }] }
  | .handoff j H, u =>
    if Allowed o u H then
      { owner := j, floor := H, log := u.log,
        node := if o.moveSeen then Function.update u.node j { u.node j with seen := u.own.seen ++ (u.node j).seen }
                else u.node }
    else u

/-- The effect of a sequence of steps. -/
def run (o : Opts) (u : UState) (as : List Step) : UState := as.foldl (fun u a => exec o a u) u

/-- The states some execution reaches. -/
inductive Reach (o : Opts) : UState → Prop
  | init : Reach o UState.init
  | step {u : UState} (a : Step) : Reach o u → Reach o (exec o a u)

theorem reach_run {o : Opts} {u : UState} (h : Reach o u) (as : List Step) : Reach o (run o u as) := by
  induction as generalizing u with
  | nil => exact h
  | cons a as ih => exact ih (.step a h)

theorem visible_append (a b : List Entry) (r : ReadItem) (T : Ts) :
    visible (a ++ b) r T = visible a r T ++ visible b r T := by
  simp [visible, List.flatMap_append]

theorem upd_node (u : UState) (i j : ℕ) (c : Node) : (u.upd i c).node j = if j = i then c else u.node j := by
  simp [UState.upd, Function.update_apply]

theorem stampAt_gt_clock (u : UState) (ws : List Key) : u.own.clock < stampAt u ws := by
  unfold stampAt; omega

theorem stampAt_gt_floor (u : UState) (ws : List Key) : u.floor < stampAt u ws := by
  unfold stampAt; omega

theorem stampAt_gt_cache (u : UState) {ws : List Key} {k : Key} (hk : k ∈ ws) :
    cacheAt u.own.served k < stampAt u ws := by
  have := cacheFloor_gt (served := u.own.served) hk
  unfold stampAt; omega

/-- Moving idempotency entries changes no node's clock or reads. -/
theorem moved_node (o : Opts) (u : UState) (j i : ℕ) :
    ((if o.moveSeen then Function.update u.node j { u.node j with seen := u.own.seen ++ (u.node j).seen }
      else u.node) i).clock = (u.node i).clock ∧
    ((if o.moveSeen then Function.update u.node j { u.node j with seen := u.own.seen ++ (u.node j).seen }
      else u.node) i).served = (u.node i).served := by
  split
  · rw [Function.update_apply]; split <;> (try subst_vars) <;> exact ⟨rfl, rfl⟩
  · exact ⟨rfl, rfl⟩

/-! ## Log order -/

/-- Timestamps increase along the log, and none is above both the owner's clock and the handoff timestamp. -/
structure OrderInv (u : UState) : Prop where
  ordered : u.log.Pairwise (fun a b => a.ts < b.ts)
  below : ∀ e ∈ u.log, e.ts ≤ max u.own.clock u.floor

theorem orderInv_exec {o : Opts} {u : UState} (h : OrderInv u) (a : Step) : OrderInv (exec o a u) := by
  cases a with
  | tick i d =>
    refine ⟨h.ordered, fun e he => (h.below e he).trans ?_⟩
    change max u.own.clock u.floor ≤ max ((u.upd i _).node u.owner).clock u.floor
    rw [upd_node]
    split
    · next hi => subst hi; exact max_le_max (Nat.le_add_right _ _) le_rfl
    · exact le_rfl
  | read r T =>
    change OrderInv (if T ≤ u.own.clock then _ else u)
    split
    · refine ⟨h.ordered, fun e he => (h.below e he).trans ?_⟩
      change max u.own.clock u.floor ≤ max ((u.upd u.owner _).node u.owner).clock u.floor
      rw [upd_node, if_pos rfl]
    · exact h
  | commit e =>
    change OrderInv (if e.idem ∈ u.own.seen then u else _)
    split
    · exact h
    · have hgt : ∀ x ∈ u.log, x.ts < stampAt u e.writes := fun x hx =>
        lt_of_le_of_lt (h.below x hx) (max_lt (stampAt_gt_clock u _) (stampAt_gt_floor u _))
      refine ⟨?_, ?_⟩
      · change (u.log ++ [_]).Pairwise _
        rw [List.pairwise_append]
        exact ⟨h.ordered, List.pairwise_singleton _ _, fun x hx y hy => by
          rw [List.mem_singleton] at hy; subst hy; exact hgt x hx⟩
      · intro x hx
        change x ∈ u.log ++ [_] at hx
        change x.ts ≤ max ((u.upd u.owner _).node u.owner).clock u.floor
        rw [upd_node, if_pos rfl]
        rcases List.mem_append.1 hx with hx | hx
        · exact le_max_of_le_left (le_max_of_le_right (hgt x hx).le)
        · rw [List.mem_singleton] at hx; subst hx; exact le_max_of_le_left (le_max_right _ _)
  | handoff j H =>
    change OrderInv (if Allowed o u H then _ else u)
    split
    · next ha => exact ⟨h.ordered, fun e he => le_max_of_le_right (ha.2.2 e he)⟩
    · exact h

theorem orderInv {o : Opts} {u : UState} (h : Reach o u) : OrderInv u := by
  induction h with
  | init => exact ⟨List.Pairwise.nil, by simp [UState.init]⟩
  | step a _ ih => exact orderInv_exec ih a

/-- **Log order is timestamp order**, across any number of handoffs and whatever the nodes' clocks. -/
theorem log_ordered {o : Opts} {u : UState} (h : Reach o u) : u.log.Pairwise (fun a b => a.ts < b.ts) :=
  (orderInv h).ordered

/-! ## Reads -/

/-- Every read any node served returned what the log now holds at its timestamp, and a read served by a node
that no longer owns the unit is at or below the handoff timestamp. -/
def ReadInv (u : UState) : Prop :=
  ∀ i, ∀ sv ∈ (u.node i).served,
    sv.result = visible u.log sv.item sv.ts ∧ (i ≠ u.owner → sv.ts ≤ u.floor)

theorem readInv_exec {o : Opts} (hk : o.keepFloor = true) {u : UState} (h : ReadInv u) (a : Step) :
    ReadInv (exec o a u) := by
  cases a with
  | tick i d =>
    intro j sv hsv
    change sv ∈ ((u.upd i _).node j).served at hsv
    rw [upd_node] at hsv
    split at hsv
    · next hji => subst hji; exact h _ sv hsv
    · exact h j sv hsv
  | read r T =>
    change ReadInv (if T ≤ u.own.clock then _ else u)
    split
    · intro j sv hsv
      change sv ∈ ((u.upd u.owner _).node j).served at hsv
      rw [upd_node] at hsv
      split at hsv
      · next hj =>
        rcases List.mem_cons.1 hsv with rfl | hsv
        · exact ⟨rfl, fun hne => absurd hj hne⟩
        · exact h _ sv (hj ▸ hsv)
      · exact h j sv hsv
    · exact h
  | commit e =>
    change ReadInv (if e.idem ∈ u.own.seen then u else _)
    split
    · exact h
    · intro j sv hsv
      change sv ∈ ((u.upd u.owner _).node j).served at hsv
      rw [upd_node] at hsv
      have hsv' : sv ∈ (u.node j).served := by
        split at hsv
        · next hj => subst hj; exact hsv
        · exact hsv
      have ⟨hres, hfl⟩ := h j sv hsv'
      refine ⟨?_, hfl⟩
      change sv.result = visible (u.log ++ [_]) sv.item sv.ts
      rw [visible_append, visible_eq_nil (l := [_]), List.append_nil]
      · exact hres
      · intro x hx k hkw hc
        rw [List.mem_singleton] at hx
        subst hx
        by_cases hj : j = u.owner
        · subst hj
          exact lt_of_le_of_lt (cacheAt_ge hsv' hc) (stampAt_gt_cache u hkw)
        · exact lt_of_le_of_lt (hfl hj) (stampAt_gt_floor u _)
  | handoff j H =>
    change ReadInv (if Allowed o u H then _ else u)
    split
    · next ha =>
      intro i sv hsv
      have hsv' : sv ∈ (u.node i).served := (moved_node o u j i).2 ▸ hsv
      have ⟨hres, hfl⟩ := h i sv hsv'
      refine ⟨hres, fun _ => ?_⟩
      by_cases hi : i = u.owner
      · subst hi; exact ha.2.1 sv hsv'
      · exact (hfl hi).trans (ha.1 hk)
    · exact h

theorem readInv {o : Opts} (hk : o.keepFloor = true) {u : UState} (h : Reach o u) : ReadInv u := by
  induction h with
  | init => intro i sv hsv; simp [UState.init] at hsv
  | step a _ ih => exact readInv_exec hk ih a

/-- **A handoff never invalidates a read.** Every read served by any owner of the unit, past or present,
returned exactly the versions the log now holds at its timestamp. -/
theorem read_exact {o : Opts} (hk : o.keepFloor = true) {u : UState} (h : Reach o u) {i : ℕ} {sv : Served}
    (hsv : sv ∈ (u.node i).served) : sv.result = visible u.log sv.item sv.ts :=
  (readInv hk h i sv hsv).1

/-! ## Idempotency -/

/-- No key is in the log twice, and the owner has seen every key in it. -/
structure IdemInv (u : UState) : Prop where
  nodup : (u.log.map Entry.idem).Nodup
  seen : ∀ e ∈ u.log, e.idem ∈ u.own.seen

theorem idemInv_exec {o : Opts} (hm : o.moveSeen = true) {u : UState} (h : IdemInv u) (a : Step) :
    IdemInv (exec o a u) := by
  cases a with
  | tick i d =>
    refine ⟨h.nodup, fun e he => ?_⟩
    change e.idem ∈ ((u.upd i _).node u.owner).seen
    rw [upd_node]
    split
    · next hi => subst hi; exact h.seen e he
    · exact h.seen e he
  | read r T =>
    change IdemInv (if T ≤ u.own.clock then _ else u)
    split
    · refine ⟨h.nodup, fun e he => ?_⟩
      change e.idem ∈ ((u.upd u.owner _).node u.owner).seen
      rw [upd_node, if_pos rfl]
      exact h.seen e he
    · exact h
  | commit e =>
    change IdemInv (if e.idem ∈ u.own.seen then u else _)
    split
    · exact h
    · next hn =>
      refine ⟨?_, fun x hx => ?_⟩
      · change ((u.log ++ [_]).map Entry.idem).Nodup
        rw [List.map_append, List.nodup_append]
        refine ⟨h.nodup, List.nodup_singleton _, fun a ha b hb => ?_⟩
        simp only [List.map_cons, List.map_nil, List.mem_singleton] at hb
        subst hb
        intro hab
        obtain ⟨x, hx, hxa⟩ := List.mem_map.1 ha
        exact hn (by rw [← hab, ← hxa]; exact h.seen x hx)
      · change x ∈ u.log ++ [_] at hx
        change x.idem ∈ ((u.upd u.owner _).node u.owner).seen
        rw [upd_node, if_pos rfl]
        rcases List.mem_append.1 hx with hx | hx
        · exact List.mem_cons_of_mem _ (h.seen x hx)
        · rw [List.mem_singleton] at hx; subst hx; exact List.mem_cons_self
  | handoff j H =>
    change IdemInv (if Allowed o u H then _ else u)
    split
    · refine ⟨h.nodup, fun e he => ?_⟩
      simp only [UState.own, Function.update_self]
      exact List.mem_append_left _ (h.seen e he)
    · exact h

theorem idemInv {o : Opts} (hm : o.moveSeen = true) {u : UState} (h : Reach o u) : IdemInv u := by
  induction h with
  | init => exact ⟨List.nodup_nil, by simp [UState.init]⟩
  | step a _ ih => exact idemInv_exec hm ih a

/-- **No commit is decided twice.** Across any number of handoffs, no idempotency key is in the unit's log
twice, so a commit resent to the new owner is answered, not committed again. -/
theorem no_double_commit {o : Opts} (hm : o.moveSeen = true) {u : UState} (h : Reach o u) :
    (u.log.map Entry.idem).Nodup :=
  (idemInv hm h).nodup

/-! ## Without the conditions -/

/-- Node `0` serves a read of key `1` at `5`, hands the unit to node `1` at `5`, node `1` hands it straight to
node `2` at `0`, and node `2` commits a write to key `1`. -/
def floorSteps : List Step :=
  [.tick 0 5, .read (.key 1) 5, .handoff 1 5, .handoff 2 0, .commit ⟨0, 0, 0, 0, [1], []⟩]

/-- Where `floorSteps` leads without `keepFloor`. -/
def floorEnd : UState := run { keepFloor := false } UState.init floorSteps

theorem floor_facts :
    (floorEnd.node 0).served = [⟨.key 1, 5, []⟩] ∧ floorEnd.log = [⟨0, 0, 0, 1, [1], []⟩] := by
  decide +kernel

/-- **The handoff timestamp must not fall.** Without `keepFloor`, a node that took the unit over and did
nothing can hand it on below a read an earlier owner served, and the next owner's commit appears beneath that
read. -/
theorem forget_floor_breaks_read :
    ∃ u, Reach { keepFloor := false } u ∧ ∃ sv ∈ (u.node 0).served, sv.result ≠ visible u.log sv.item sv.ts := by
  obtain ⟨hs, hl⟩ := floor_facts
  refine ⟨floorEnd, reach_run .init floorSteps, ⟨.key 1, 5, []⟩, by simp [hs], ?_⟩
  rw [hl]
  decide

/-- Node `0` commits with idempotency key `7`, hands the unit to node `1` at `1`, and the commit is resent to
node `1`. -/
def seenSteps : List Step :=
  [.commit ⟨0, 7, 0, 0, [1], []⟩, .handoff 1 1, .commit ⟨0, 7, 0, 0, [1], []⟩]

/-- Where `seenSteps` leads without `moveSeen`. -/
def seenEnd : UState := run { moveSeen := false } UState.init seenSteps

theorem seen_facts : seenEnd.log = [⟨0, 7, 0, 1, [1], []⟩, ⟨0, 7, 0, 2, [1], []⟩] := by
  decide +kernel

/-- **The idempotency entries must move.** Without `moveSeen`, a commit resent to the new owner after a handoff
is committed a second time. -/
theorem forget_seen_commits_twice :
    ∃ u, Reach { moveSeen := false } u ∧ ¬ (u.log.map Entry.idem).Nodup := by
  refine ⟨seenEnd, reach_run .init seenSteps, ?_⟩
  rw [seen_facts]
  decide

end Knowledge.Handoff
