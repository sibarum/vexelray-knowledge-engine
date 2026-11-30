import KnowledgeProofs.Safety
import KnowledgeProofs.ClockSync

/-!
# Knowledge engine: partial copies and per-unit leads

architecture.md §11.1: a shard is one log with one sequencer, holding several placement units. A copy consumes
the log filtered to some of the units, so copies of a shard can overlap without being identical. The closed
timestamp and the visibility knob are per unit.

This file models one shard: one sequencer with a clock, a **lead per unit**, a closed timestamp per unit and
the last timestamp it gave each unit; and copies, each holding a fixed set of units. The shard's stream carries
commits and per-unit closed timestamps; a copy sees the commits restricted to its units' keys. A commit is
stamped above the clock plus the largest lead among the units it writes, and above the last timestamp of each
of them. A copy serves a read only if every key it covers is in one of its units and every such unit is closed
at or above the read.

## What is proved

* `partial_read_exact`: a read served by any copy returned exactly the versions the whole shard's log holds at
  its timestamp, though the copy holds only some units. So reads at one timestamp on different copies are parts
  of one snapshot (`cross_copy_snapshot`), and a transaction may read different units from different copies.
* `unit_ordered`: commits are in timestamp order **within each unit**.
* `mixed_leads_unordered`: they need not be across units. With different leads in one shard, a commit to a
  leading unit and then one to a trailing unit appear in the log in the opposite order to their timestamps.
* `hlc_refuses_lead`: a leading stamp is more than `max_offset` ahead of the physical clock, so a node whose
  HLC follows §6.2's rule refuses it. Leading stamps cannot be HLC observations.

## Not covered

* Commit wait, handoff and idempotency, which `Copies.lean`, `Moving.lean` and `Handoff.lean` cover.
* Units are fixed: no unit moves between shards here.
-/

namespace Knowledge.Partial

/-- What the shard sends: a commit, or a closed timestamp for one unit. -/
inductive Msg where
  | entry (e : Entry)
  | close (u : ℕ) (c : Ts)
  deriving DecidableEq, Repr

def Msg.entry? : Msg → Option Entry
  | .entry e => some e
  | .close _ _ => none

def entries (l : List Msg) : List Entry := l.filterMap Msg.entry?

/-- The highest closed timestamp for unit `u` in a stream, or `0`. -/
def closedU (u : ℕ) : List Msg → Ts
  | [] => 0
  | .entry _ :: l => closedU u l
  | .close u' c :: l => if u' = u then max c (closedU u l) else closedU u l

theorem entries_append (a b : List Msg) : entries (a ++ b) = entries a ++ entries b := by
  simp [entries, List.filterMap_append]

theorem closedU_append (u : ℕ) (a b : List Msg) : closedU u (a ++ b) = max (closedU u a) (closedU u b) := by
  induction a with
  | nil => simp [closedU]
  | cons m a ih =>
    cases m with
    | entry e => simp [closedU, ih]
    | close u' c =>
      simp only [closedU, List.cons_append]
      split_ifs <;> simp [ih, max_assoc]

theorem closedU_take_le (u : ℕ) (l : List Msg) (k : ℕ) : closedU u (l.take k) ≤ closedU u l := by
  conv_rhs => rw [← List.take_append_drop k l]
  rw [closedU_append]
  exact le_max_left _ _

theorem visible_append (a b : List Entry) (r : ReadItem) (T : Ts) :
    visible (a ++ b) r T = visible a r T ++ visible b r T := by
  simp [visible, List.flatMap_append]

/-- The largest value of `f` over `ws`, or `0`. -/
def maxOver (f : Key → ℕ) (ws : List Key) : ℕ := ws.foldr (fun k m => max (f k) m) 0

theorem le_maxOver {f : Key → ℕ} {ws : List Key} {k : Key} (hk : k ∈ ws) : f k ≤ maxOver f ws := by
  induction ws with
  | nil => simp at hk
  | cons x ws ih =>
    change f k ≤ max (f x) (maxOver f ws)
    rcases List.mem_cons.1 hk with rfl | hk
    · exact le_max_left _ _
    · exact le_max_of_le_right (ih hk)

/-- The keys a read covers, as a list. -/
def keysOf : ReadItem → List Key
  | .key k => [k]
  | .range lo hi => List.range' lo (hi + 1 - lo)

theorem mem_keysOf {r : ReadItem} {k : Key} (h : r.covers k = true) : k ∈ keysOf r := by
  cases r with
  | key k' =>
    simp only [ReadItem.covers, beq_iff_eq] at h
    simp [keysOf, h]
  | range lo hi =>
    simp only [ReadItem.covers, Bool.and_eq_true, decide_eq_true_eq] at h
    simp only [keysOf, List.mem_range'_1]
    omega

/-- The shard's layout. -/
structure Opts where
  /-- The unit each key belongs to. -/
  unitOf : Key → ℕ
  /-- Each unit's lead. -/
  lead : ℕ → ℕ
  /-- The units copy `i` holds. -/
  units : ℕ → List ℕ

/-- The sequencer. -/
structure Owner where
  clock : Ts
  closed : ℕ → Ts
  /-- The last timestamp given to a commit writing each unit. -/
  last : ℕ → Ts

structure Copy where
  pos : ℕ
  served : List Served

structure Shard where
  owner : Owner
  stream : List Msg
  copy : ℕ → Copy

def Shard.init : Shard := ⟨⟨0, fun _ => 0, fun _ => 0⟩, [], fun _ => ⟨0, []⟩⟩

def Shard.received (s : Shard) (i : ℕ) : List Msg := s.stream.take (s.copy i).pos

/-- A commit writing `ws` is stamped above the clock plus the largest lead among its units, and above the last
timestamp of each of them. -/
def stamp (o : Opts) (s : Shard) (ws : List Key) : Ts :=
  max (s.owner.clock + maxOver (fun k => o.lead (o.unitOf k)) ws + 1)
    (maxOver (fun k => s.owner.last (o.unitOf k)) ws + 1)

/-- Whether a commit writing `ws` writes unit `u`. -/
def writesUnit (o : Opts) (ws : List Key) (u : ℕ) : Bool := ws.any (fun k => o.unitOf k == u)

/-- A commit as a copy holding units `U` sees it: only its writes to those units. -/
def restrict (o : Opts) (U : List ℕ) (e : Entry) : Entry :=
  { e with writes := e.writes.filter (fun k => decide (o.unitOf k ∈ U)) }

/-- Copy `i`'s view of the commits it has received. -/
def copyView (o : Opts) (s : Shard) (i : ℕ) : List Entry := (entries (s.received i)).map (restrict o (o.units i))

/-- Copy `i` may serve a read of `r` at `T`: every key it covers is in one of its units, closed at or above `T`. -/
def CanRead (o : Opts) (s : Shard) (i : ℕ) (r : ReadItem) (T : Ts) : Prop :=
  ∀ k ∈ keysOf r, o.unitOf k ∈ o.units i ∧ T ≤ closedU (o.unitOf k) (s.received i)

instance (o : Opts) (s : Shard) (i : ℕ) (r : ReadItem) (T : Ts) : Decidable (CanRead o s i r T) := by
  unfold CanRead; infer_instance

inductive Step where
  | tick (d : ℕ)
  | commit (e : Entry)
  | close (u : ℕ) (c : Ts)
  | deliver (i : ℕ)
  | read (i : ℕ) (r : ReadItem) (T : Ts)

def Shard.updCopy (s : Shard) (i : ℕ) (c : Copy) : Shard := { s with copy := Function.update s.copy i c }

def exec (o : Opts) : Step → Shard → Shard
  | .tick d, s => { s with owner := { s.owner with clock := s.owner.clock + d } }
  | .commit e, s =>
    { s with
      owner := { s.owner with
        last := fun u => if writesUnit o e.writes u then stamp o s e.writes else s.owner.last u }
      stream := s.stream ++ [.entry { e with ts := stamp o s e.writes }] }
  | .close u c, s =>
    { s with
      owner := { s.owner with
        closed := Function.update s.owner.closed u
          (max (s.owner.closed u) (min c (s.owner.clock + o.lead u))) }
      stream := s.stream ++ [.close u (max (s.owner.closed u) (min c (s.owner.clock + o.lead u)))] }
  | .deliver i, s => s.updCopy i { s.copy i with pos := min ((s.copy i).pos + 1) s.stream.length }
  | .read i r T, s =>
    if CanRead o s i r T then
      s.updCopy i { s.copy i with served := ⟨r, T, visible (copyView o s i) r T⟩ :: (s.copy i).served }
    else s

def run (o : Opts) (s : Shard) (as : List Step) : Shard := as.foldl (fun s a => exec o a s) s

inductive Reach (o : Opts) : Shard → Prop
  | init : Reach o Shard.init
  | step {s : Shard} (a : Step) : Reach o s → Reach o (exec o a s)

theorem reach_run {o : Opts} {s : Shard} (h : Reach o s) (as : List Step) : Reach o (run o s as) := by
  induction as generalizing s with
  | nil => exact h
  | cons a as ih => exact ih (.step a h)

theorem updCopy_copy (s : Shard) (i j : ℕ) (c : Copy) :
    (s.updCopy i c).copy j = if j = i then c else s.copy j := by
  simp [Shard.updCopy, Function.update_apply]

/-! ## Reading through a filter -/

/-- A copy's restricted view shows the same versions as the full commits, for a read confined to its units. -/
theorem visible_restrict (o : Opts) (U : List ℕ) (l : List Entry) {r : ReadItem} {T : Ts}
    (hU : ∀ k, r.covers k = true → o.unitOf k ∈ U) : visible (l.map (restrict o U)) r T = visible l r T := by
  simp only [visible, List.flatMap_map]
  apply List.flatMap_congr
  intro e _
  have hf : List.filter r.covers (List.filter (fun k => decide (o.unitOf k ∈ U)) e.writes) =
      List.filter r.covers e.writes := by
    rw [List.filter_filter]
    apply List.filter_congr
    intro x _
    cases hx : r.covers x
    · simp
    · simp [hU x hx]
  simp only [versions, restrict, hf]

/-- What every execution keeps. -/
structure Inv (o : Opts) (s : Shard) : Prop where
  closed_le : ∀ u, s.owner.closed u ≤ s.owner.clock + o.lead u
  stream_le : ∀ u, closedU u s.stream ≤ s.owner.closed u
  after_close : ∀ p, ∀ e ∈ entries (s.stream.drop p), ∀ k ∈ e.writes, closedU (o.unitOf k) (s.stream.take p) < e.ts
  served : ∀ i, ∀ sv ∈ (s.copy i).served, sv.result = visible (entries s.stream) sv.item sv.ts ∧
    ∀ k ∈ keysOf sv.item, sv.ts ≤ closedU (o.unitOf k) s.stream
  last_ge : ∀ e ∈ entries s.stream, ∀ k ∈ e.writes, e.ts ≤ s.owner.last (o.unitOf k)
  ordered : ∀ u, ((entries s.stream).filter (fun e => writesUnit o e.writes u)).Pairwise (fun a b => a.ts < b.ts)

theorem inv_init (o : Opts) : Inv o Shard.init where
  closed_le := fun _ => Nat.zero_le _
  stream_le := fun _ => le_refl _
  after_close := by simp [Shard.init, entries]
  served := by simp [Shard.init]
  last_ge := by simp [Shard.init, entries]
  ordered := by simp [Shard.init, entries]

theorem read_result {o : Opts} {s : Shard} (h : Inv o s) {i : ℕ} {r : ReadItem} {T : Ts} (hc : CanRead o s i r T) :
    visible (copyView o s i) r T = visible (entries s.stream) r T := by
  unfold copyView
  rw [visible_restrict o _ _ (fun k hk => (hc k (mem_keysOf hk)).1)]
  unfold Shard.received
  conv_rhs => rw [← List.take_append_drop (s.copy i).pos s.stream]
  rw [entries_append, visible_append, visible_eq_nil (l := entries (s.stream.drop (s.copy i).pos)), List.append_nil]
  intro e he k hk hcov
  exact lt_of_le_of_lt (hc k (mem_keysOf hcov)).2 (h.after_close _ e he k hk)

theorem writesUnit_of_mem {o : Opts} {ws : List Key} {k : Key} (hk : k ∈ ws) : writesUnit o ws (o.unitOf k) = true :=
  List.any_eq_true.2 ⟨k, hk, beq_self_eq_true _⟩

theorem exists_of_writesUnit {o : Opts} {ws : List Key} {u : ℕ} (h : writesUnit o ws u = true) :
    ∃ k ∈ ws, o.unitOf k = u := by
  obtain ⟨k, hk, he⟩ := List.any_eq_true.1 h
  exact ⟨k, hk, beq_iff_eq.1 he⟩

theorem inv_exec {o : Opts} {s : Shard} (h : Inv o s) (a : Step) : Inv o (exec o a s) := by
  cases a with
  | tick d =>
    have hc : ∀ u, s.owner.closed u ≤ s.owner.clock + d + o.lead u := fun u => by
      have := h.closed_le u
      omega
    exact { h with closed_le := hc }
  | deliver i =>
    refine { h with served := fun j sv hsv => ?_ }
    change sv ∈ ((s.updCopy i _).copy j).served at hsv
    rw [updCopy_copy] at hsv
    split at hsv
    · next hj => subst hj; exact h.served _ sv hsv
    · exact h.served j sv hsv
  | read i r T =>
    change Inv o (if CanRead o s i r T then _ else s)
    split
    · next hc =>
      refine { h with served := fun j sv hsv => ?_ }
      rw [updCopy_copy] at hsv
      split at hsv
      · next hj =>
        subst hj
        rcases List.mem_cons.1 hsv with rfl | hsv
        · exact ⟨read_result h hc, fun k hk => (hc k hk).2.trans (closedU_take_le _ _ _)⟩
        · exact h.served _ sv hsv
      · exact h.served j sv hsv
    · exact h
  | close u c =>
    have hnone : entries [Msg.close u (max (s.owner.closed u) (min c (s.owner.clock + o.lead u)))] = [] := rfl
    have hcl : ∀ u', closedU u' s.stream ≤
        closedU u' (s.stream ++ [Msg.close u (max (s.owner.closed u) (min c (s.owner.clock + o.lead u)))]) := by
      intro u'; rw [closedU_append]; exact le_max_left _ _
    refine ⟨fun u' => ?_, fun u' => ?_, fun p e he k hk => ?_, fun j sv hsv => ?_, fun e he => ?_, fun u' => ?_⟩
    · change Function.update s.owner.closed u _ u' ≤ s.owner.clock + o.lead u'
      rw [Function.update_apply]
      split
      · next hu => subst hu; exact max_le (h.closed_le _) (min_le_right _ _)
      · exact h.closed_le u'
    · change closedU u' (s.stream ++ _) ≤ Function.update s.owner.closed u _ u'
      rw [closedU_append, Function.update_apply]
      split
      · next hu =>
        subst hu
        refine max_le ((h.stream_le _).trans (le_max_left _ _)) ?_
        simp [closedU]
      · next hu =>
        refine max_le (h.stream_le u') ?_
        simp [closedU, Ne.symm hu]
    · change e ∈ entries ((s.stream ++ _).drop p) at he
      change closedU (o.unitOf k) ((s.stream ++ _).take p) < e.ts
      by_cases hp : p ≤ s.stream.length
      · rw [List.drop_append_of_le_length hp, entries_append, hnone, List.append_nil] at he
        rw [List.take_append_of_le_length hp]
        exact h.after_close p e he k hk
      · rw [List.drop_eq_nil_of_le (by simp only [List.length_append, List.length_singleton]; omega)] at he
        simp [entries] at he
    · have ⟨hres, hts⟩ := h.served j sv hsv
      refine ⟨?_, fun k hk => (hts k hk).trans (hcl _)⟩
      change sv.result = visible (entries (s.stream ++ _)) sv.item sv.ts
      rw [entries_append, hnone, List.append_nil]
      exact hres
    · change e ∈ entries (s.stream ++ _) at he
      rw [entries_append, hnone, List.append_nil] at he
      exact h.last_ge e he
    · change ((entries (s.stream ++ _)).filter _).Pairwise _
      rw [entries_append, hnone, List.append_nil]
      exact h.ordered u'
  | commit e =>
    -- the new commit, and the facts about its timestamp
    have hlead : ∀ k ∈ e.writes, s.owner.clock + o.lead (o.unitOf k) < stamp o s e.writes := by
      intro k hk
      have := le_maxOver (f := fun k => o.lead (o.unitOf k)) hk
      unfold stamp; omega
    have hlast : ∀ k ∈ e.writes, s.owner.last (o.unitOf k) < stamp o s e.writes := by
      intro k hk
      have := le_maxOver (f := fun k => s.owner.last (o.unitOf k)) hk
      unfold stamp; omega
    have hgt : ∀ k ∈ e.writes, closedU (o.unitOf k) s.stream < stamp o s e.writes := fun k hk =>
      lt_of_le_of_lt ((h.stream_le _).trans (h.closed_le _)) (hlead k hk)
    have hent : entries [Msg.entry { e with ts := stamp o s e.writes }] = [{ e with ts := stamp o s e.writes }] := rfl
    have hcl : ∀ u, closedU u (s.stream ++ [Msg.entry { e with ts := stamp o s e.writes }]) = closedU u s.stream := by
      intro u; rw [closedU_append]; simp [closedU]
    refine ⟨h.closed_le, fun u => ?_, fun p x hx k hk => ?_, fun j sv hsv => ?_, fun x hx k hk => ?_, fun u => ?_⟩
    · change closedU u (s.stream ++ _) ≤ _
      rw [hcl]; exact h.stream_le u
    · change x ∈ entries ((s.stream ++ _).drop p) at hx
      change closedU (o.unitOf k) ((s.stream ++ _).take p) < x.ts
      by_cases hp : p ≤ s.stream.length
      · rw [List.drop_append_of_le_length hp, entries_append, hent] at hx
        rw [List.take_append_of_le_length hp]
        rcases List.mem_append.1 hx with hx | hx
        · exact h.after_close p x hx k hk
        · rw [List.mem_singleton] at hx
          subst hx
          exact lt_of_le_of_lt (closedU_take_le _ _ _) (hgt k hk)
      · rw [List.drop_eq_nil_of_le (by simp only [List.length_append, List.length_singleton]; omega)] at hx
        simp [entries] at hx
    · have ⟨hres, hts⟩ := h.served j sv hsv
      refine ⟨?_, fun k hk => by
        change sv.ts ≤ closedU (o.unitOf k) (s.stream ++ _); rw [hcl]; exact hts k hk⟩
      change sv.result = visible (entries (s.stream ++ _)) sv.item sv.ts
      rw [entries_append, hent, visible_append, visible_eq_nil (l := [_]), List.append_nil]
      · exact hres
      · intro x hx k hk hcov
        rw [List.mem_singleton] at hx
        subst hx
        exact lt_of_le_of_lt (hts k (mem_keysOf hcov)) (hgt k hk)
    · change x ∈ entries (s.stream ++ _) at hx
      change x.ts ≤ (if writesUnit o e.writes (o.unitOf k) then stamp o s e.writes else s.owner.last (o.unitOf k))
      rw [entries_append, hent] at hx
      rcases List.mem_append.1 hx with hx | hx
      · split
        · next hw =>
          obtain ⟨k', hk', hu⟩ := exists_of_writesUnit hw
          exact (h.last_ge x hx k hk).trans (le_of_lt (hu ▸ hlast k' hk'))
        · exact h.last_ge x hx k hk
      · rw [List.mem_singleton] at hx
        subst hx
        rw [if_pos (writesUnit_of_mem hk)]
    · change ((entries (s.stream ++ _)).filter _).Pairwise _
      rw [entries_append, hent, List.filter_append, List.pairwise_append]
      refine ⟨h.ordered u, List.Pairwise.sublist List.filter_sublist (List.pairwise_singleton _ _),
        fun x hx y hy => ?_⟩
      rw [List.mem_filter] at hx hy
      rw [List.mem_singleton] at hy
      obtain ⟨hy, hyw⟩ := hy
      subst hy
      obtain ⟨k, hk, hu⟩ := exists_of_writesUnit hx.2
      obtain ⟨k', hk', hu'⟩ := exists_of_writesUnit hyw
      have := h.last_ge x hx.1 k hk
      rw [hu] at this
      rw [← hu'] at this
      exact lt_of_le_of_lt this (hlast k' hk')

theorem inv {o : Opts} {s : Shard} (h : Reach o s) : Inv o s := by
  induction h with
  | init => exact inv_init o
  | step a _ ih => exact inv_exec ih a

/-! ## Results -/

/-- **A partial copy's reads are exact.** A read served by any copy, which holds only some of the shard's units,
returned exactly the versions the whole shard's log holds at its timestamp, in every later state. -/
theorem partial_read_exact {o : Opts} {s : Shard} (h : Reach o s) {i : ℕ} {sv : Served}
    (hsv : sv ∈ (s.copy i).served) : sv.result = visible (entries s.stream) sv.item sv.ts :=
  ((inv h).served i sv hsv).1

/-- **Copies' reads at one timestamp are parts of one snapshot.** Reads at the same timestamp on any two copies,
of any units each holds, both returned what the shard's log holds at that timestamp. -/
theorem cross_copy_snapshot {o : Opts} {s : Shard} (h : Reach o s) {i j : ℕ} {sv sv' : Served}
    (hsv : sv ∈ (s.copy i).served) (hsv' : sv' ∈ (s.copy j).served) (ht : sv.ts = sv'.ts) :
    sv.result = visible (entries s.stream) sv.item sv.ts ∧ sv'.result = visible (entries s.stream) sv'.item sv.ts :=
  ⟨partial_read_exact h hsv, ht ▸ partial_read_exact h hsv'⟩

/-- **Each unit's commits are in timestamp order.** -/
theorem unit_ordered {o : Opts} {s : Shard} (h : Reach o s) (u : ℕ) :
    ((entries s.stream).filter (fun e => writesUnit o e.writes u)).Pairwise (fun a b => a.ts < b.ts) :=
  (inv h).ordered u

/-! ## Mixed leads in one shard -/

/-- Unit `0` leads by `10`; every other unit has no lead. Each key is its own unit. -/
def mixed : Opts := ⟨id, fun u => if u = 0 then 10 else 0, fun _ => []⟩

/-- A commit to unit `0`, then one to unit `1`, both at clock `0`. -/
def mixedSteps : List Step := [.commit ⟨0, 0, 0, 0, [0], []⟩, .commit ⟨1, 1, 0, 0, [1], []⟩]

def mixedEnd : Shard := run mixed Shard.init mixedSteps

theorem mixed_facts : entries mixedEnd.stream = [⟨0, 0, 0, 11, [0], []⟩, ⟨1, 1, 0, 1, [1], []⟩] := by
  decide +kernel

/-- **With mixed leads, the shard's log is not in timestamp order.** The leading unit's commit is stamped `11`,
the trailing unit's, which comes after it in the log, `1`. -/
theorem mixed_leads_unordered :
    ∃ s, Reach mixed s ∧ ¬ (entries s.stream).Pairwise (fun a b => a.ts < b.ts) := by
  refine ⟨mixedEnd, reach_run .init mixedSteps, ?_⟩
  rw [mixed_facts]
  decide

/-- **A node's HLC refuses a leading stamp.** A stamp `λ + 1` ahead of the physical clock with `λ ≥ max_offset`
is beyond what §6.2 lets an HLC accept, so the HLC ignores it (`ClockSync.hlcStep`). Leading stamps must be kept
out of the HLC, not observed by it. -/
theorem hlc_refuses_lead (pt : ℝ → ℝ) {maxOffset lead : ℝ} (hl : maxOffset ≤ lead) (hlc t : ℝ) :
    ClockSync.hlcStep pt maxOffset hlc ⟨t, some (pt t + lead + 1)⟩ = hlc := by
  unfold ClockSync.hlcStep
  simp only
  rw [if_neg (by linarith)]

end Knowledge.Partial
