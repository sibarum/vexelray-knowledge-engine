import Mathlib

/-!
# Knowledge engine: building an index on a populated table

Slice-2 §7.7 builds an index while writers run, in four stages:

1. **Write-only.** A DDL commit at `B` adds the index. Every commit after `B` maintains it: a row change from `u`
   to `v` tombstones the entry for `u` and adds the entry for `v` (nothing if `u = v`).
2. **Backfill.** For each row present at snapshot `B`, an entry is written **stamped `B`**, after commits above
   `B` have already been applied: a write below the applied watermark, which nothing else does.
3. (Validation of a unique index is not modelled.)
4. **Public.** A DDL commit at `P` publishes the index once every row present at `B` is backfilled, and the index
   is read only at snapshots at or above `P`.

The store keeps an index entry's versions in timestamp order, and a read at `T` takes the newest version at or
below it. So the index's versions here are those at `B` (`idxB`, the backfill's) and those after `B` (`idxA`, the
commits', in timestamp order). Writing at `B` is putting an entry in `idxB` at any time.

* `backfill_exact`: once the index is public at `P`, at every `T ≥ P` an entry `(v, r)` is present exactly when
  row `r` has value `v` at `T`.
* `index_reads_exact`, `served_stable`: every index read served is at or above `P`, saw exactly the rows at its
  timestamp, and sees the same in every later state.
* `early_publish_misses`: publishing before the backfill is done serves a read that misses a row.

## Choices the model makes

* The sequencer is abstracted to its timestamp rule: commits are applied one at a time, each above the clock.
  A row change's `u` is the row's latest value. That is what the conflict check gives: a commit whose row changed
  after its snapshot conflicts (slice-1 §7.6), and a commit whose snapshot is before `B` conflicts on the table's
  catalog row (slice-1 §7.4), so every commit above `B` maintains the index with the right `u`.
* One indexed column per row, a natural number or absent; one row per commit. Rows are independent: every action
  touches one row's entries.
* Reads of rows are not affected by the build and are not modelled.
-/

namespace Knowledge.Backfill

/-- A row version: row `r` has value `v` (or is absent) from `ts` on. -/
structure RowW where
  ts : ℕ
  r : ℕ
  v : Option ℕ
  deriving DecidableEq, Repr

/-- An index entry version after `B`: entry `(v, r)` is present or tombstoned from `ts` on. -/
structure IdxW where
  ts : ℕ
  v : ℕ
  r : ℕ
  present : Bool
  deriving DecidableEq, Repr

/-- The index's life: not there, added at `B`, published at `P`. -/
inductive Stage where
  | none
  | building (B : ℕ)
  | published (B P : ℕ)
  deriving DecidableEq, Repr

/-- When the index was added, if it was. -/
def Stage.base : Stage → Option ℕ
  | .none => Option.none
  | .building B => some B
  | .published B _ => some B

structure Cfg where
  /-- Publication waits until every row present at `B` is backfilled. -/
  waitBackfill : Bool := true
  deriving DecidableEq, Repr

structure St where
  clock : ℕ
  /-- Row versions, in timestamp order. -/
  rows : List RowW
  stage : Stage
  /-- Index entries written at `B` by the backfill: all present. -/
  idxB : List (ℕ × ℕ)
  /-- Index entry versions written after `B` by commits, in timestamp order. -/
  idxA : List IdxW
  /-- Rows the backfill has done. -/
  done : List ℕ
  /-- Index reads served, by timestamp. -/
  served : List ℕ
  deriving DecidableEq, Repr

def St.init : St := ⟨0, [], .none, [], [], [], []⟩

/-- Row `r`'s value at `T`: its newest version at or below `T`. -/
def rowAt (rows : List RowW) (r T : ℕ) : Option ℕ :=
  rows.foldl (fun x w => if w.r = r ∧ w.ts ≤ T then w.v else x) none

/-- A version of entry `(v, r)` at or below `T`. -/
def Hit (v r T : ℕ) (w : IdxW) : Prop := w.v = v ∧ w.r = r ∧ w.ts ≤ T

instance (v r T : ℕ) (w : IdxW) : Decidable (Hit v r T w) := inferInstanceAs (Decidable (_ ∧ _ ∧ _))

def vstep (v r T : ℕ) (b : Bool) (w : IdxW) : Bool := if Hit v r T w then w.present else b

/-- Whether entry `(v, r)` is present in a read at `T ≥ B`: its newest version, the backfill's at `B` if no
commit's is at or below `T`. -/
def view (s : St) (v r T : ℕ) : Bool := s.idxA.foldl (vstep v r T) (decide ((v, r) ∈ s.idxB))

/-- The entries a row change from `u` to `v` at `t` writes. -/
def changes (t r : ℕ) (u v : Option ℕ) : List IdxW :=
  if u = v then [] else
    (match u with | some x => [⟨t, x, r, false⟩] | none => []) ++
      (match v with | some y => [⟨t, y, r, true⟩] | none => [])

inductive Act where
  /-- A commit sets row `r` to `v`, maintaining the index if it exists. -/
  | write (r : ℕ) (v : Option ℕ)
  /-- The DDL commit adding the index. -/
  | addIndex
  /-- The backfill writes row `r`'s entry as of `B`, stamped `B`. -/
  | backfill (r : ℕ)
  /-- The DDL commit publishing the index. -/
  | publish
  /-- A read of the index at `T`. -/
  | read (T : ℕ)
  deriving DecidableEq, Repr

def exec (c : Cfg) : Act → St → St
  | .write r v, s =>
    { s with clock := s.clock + 1, rows := s.rows ++ [⟨s.clock + 1, r, v⟩],
             idxA := if s.stage = .none then s.idxA
                     else s.idxA ++ changes (s.clock + 1) r (rowAt s.rows r s.clock) v }
  | .addIndex, s =>
    if s.stage = .none then { s with clock := s.clock + 1, stage := .building (s.clock + 1) } else s
  | .backfill r, s =>
    match s.stage with
    | .building B =>
      if r ∈ s.done then s
      else { s with done := r :: s.done,
                    idxB := match rowAt s.rows r B with
                            | some x => s.idxB ++ [(x, r)]
                            | none => s.idxB }
    | _ => s
  | .publish, s =>
    match s.stage with
    | .building B =>
      if !c.waitBackfill || s.rows.all (fun w => !decide (w.ts ≤ B) || decide (w.r ∈ s.done)) then
        { s with clock := s.clock + 1, stage := .published B (s.clock + 1) }
      else s
    | _ => s
  | .read T, s =>
    match s.stage with
    | .published _ P => if P ≤ T ∧ T ≤ s.clock then { s with served := T :: s.served } else s
    | _ => s

def run (c : Cfg) (s : St) (as : List Act) : St := as.foldl (fun s a => exec c a s) s

inductive Reach (c : Cfg) : St → Prop
  | init : Reach c St.init
  | step {s : St} (a : Act) : Reach c s → Reach c (exec c a s)

theorem reach_run {c : Cfg} {s : St} (h : Reach c s) (as : List Act) : Reach c (run c s as) := by
  induction as generalizing s with
  | nil => exact h
  | cons a as ih => exact ih (h.step a)

/-! ## Rows -/

theorem rowAt_snoc (rows : List RowW) (w : RowW) (r T : ℕ) :
    rowAt (rows ++ [w]) r T = if w.r = r ∧ w.ts ≤ T then w.v else rowAt rows r T := by
  simp [rowAt, List.foldl_append]

/-- Above every version, a row's value no longer changes. -/
theorem rowAt_ge {rows : List RowW} {c T : ℕ} (h : ∀ w ∈ rows, w.ts ≤ c) (hT : c ≤ T) (r : ℕ) :
    rowAt rows r T = rowAt rows r c := by
  induction rows using List.reverseRecOn with
  | nil => rfl
  | append_singleton l w ih =>
    have hw := h w (by simp)
    rw [rowAt_snoc, rowAt_snoc, ih fun x hx => h x (by simp [hx])]
    have : w.ts ≤ T := le_trans hw hT
    simp [this, hw]

/-- A row with no version at or below `B` is absent at `B`. -/
theorem rowAt_none {rows : List RowW} {r B : ℕ} (h : ∀ w ∈ rows, w.r = r → B < w.ts) :
    rowAt rows r B = none := by
  induction rows using List.reverseRecOn with
  | nil => rfl
  | append_singleton l w ih =>
    rw [rowAt_snoc, ih fun x hx => h x (by simp [hx])]
    have := h w (by simp)
    split_ifs with hc
    · exact absurd hc.2 (Nat.not_le.2 (this hc.1))
    · rfl

/-! ## Folding the index's versions -/

theorem fold_miss {v r T : ℕ} {l : List IdxW} (h : ∀ w ∈ l, ¬ Hit v r T w) (b : Bool) :
    l.foldl (vstep v r T) b = b := by
  induction l generalizing b with
  | nil => rfl
  | cons w l ih =>
    simp only [List.foldl_cons, vstep, if_neg (h w (by simp))]
    exact ih (fun x hx => h x (by simp [hx])) b

/-- With a version at or below `T`, the entry's state does not depend on what came before. -/
theorem fold_indep {v r T : ℕ} {l : List IdxW} (h : ∃ w ∈ l, Hit v r T w) (b b' : Bool) :
    l.foldl (vstep v r T) b = l.foldl (vstep v r T) b' := by
  induction l generalizing b b' with
  | nil => simp at h
  | cons w l ih =>
    simp only [List.foldl_cons]
    by_cases hl : ∃ x ∈ l, Hit v r T x
    · exact ih hl _ _
    · obtain ⟨x, hx, hh⟩ := h
      have hw : Hit v r T w := by
        rcases List.mem_cons.1 hx with rfl | hx
        · exact hh
        · exact absurd ⟨x, hx, hh⟩ hl
      simp only [vstep, if_pos hw]

theorem changes_mem {t r : ℕ} {u v : Option ℕ} {w : IdxW} (h : w ∈ changes t r u v) :
    w.ts = t ∧ w.r = r ∧ (u = some w.v ∨ v = some w.v) := by
  unfold changes at h
  split_ifs at h
  · simp at h
  · cases u <;> cases v <;>
      simp only [List.nil_append, List.append_nil, List.mem_append, List.mem_singleton, List.not_mem_nil] at h <;>
      rcases h with rfl | rfl <;> simp

/-- The entry for `(v, r)` after a row change from `u` to `v'` at `t ≤ T`. -/
theorem changes_fold {t r v T : ℕ} {u v' : Option ℕ} (ht : t ≤ T) (b : Bool) :
    (changes t r u v').foldl (vstep v r T) b =
      if u = v' then b else if v' = some v then true else if u = some v then false else b := by
  unfold changes
  by_cases he : u = v'
  · simp [he]
  · rw [if_neg he, if_neg he]
    cases u <;> cases v' <;> simp_all [vstep, Hit]

/-! ## The invariant -/

/-- What holds once the index was added at `B`. -/
structure Built (s : St) (B : ℕ) : Prop where
  le : B ≤ s.clock
  after : ∀ w ∈ s.idxA, B < w.ts
  /-- The backfill's entries are the rows at `B`. -/
  bf : ∀ v r, (v, r) ∈ s.idxB → rowAt s.rows r B = some v
  /-- A backfilled row's entry at `B` is there. -/
  bd : ∀ r x, r ∈ s.done → rowAt s.rows r B = some x → (x, r) ∈ s.idxB
  /-- A row that lost its value at `B` by `T` has a version for that value since. -/
  lost : ∀ v r T, B ≤ T → rowAt s.rows r B = some v → rowAt s.rows r T ≠ some v →
    ∃ w ∈ s.idxA, Hit v r T w
  /-- A row that gained a value since `B` has a version for it. -/
  gained : ∀ v r T, B ≤ T → rowAt s.rows r B ≠ some v → rowAt s.rows r T = some v →
    ∃ w ∈ s.idxA, Hit v r T w
  /-- An entry with a version since `B` is exact. -/
  exact : ∀ v r T, B ≤ T → (∃ w ∈ s.idxA, Hit v r T w) → (view s v r T = true ↔ rowAt s.rows r T = some v)

structure Inv (c : Cfg) (s : St) : Prop where
  rows_le : ∀ w ∈ s.rows, w.ts ≤ s.clock
  idx_le : ∀ w ∈ s.idxA, w.ts ≤ s.clock
  fresh : s.stage = .none → s.idxA = [] ∧ s.idxB = [] ∧ s.done = []
  built : ∀ B, s.stage.base = some B → Built s B
  pub : ∀ B P, s.stage = .published B P → B < P ∧ P ≤ s.clock ∧
    (c.waitBackfill = true → ∀ w ∈ s.rows, w.ts ≤ B → w.r ∈ s.done)
  served : ∀ T ∈ s.served, ∃ B P, s.stage = .published B P ∧ P ≤ T ∧ T ≤ s.clock

/-- What is present is right. -/
theorem view_sound {s : St} {B v r T : ℕ} (hb : Built s B) (hT : B ≤ T) (hv : view s v r T = true) :
    rowAt s.rows r T = some v := by
  by_cases hx : ∃ w ∈ s.idxA, Hit v r T w
  · exact (hb.exact v r T hT hx).1 hv
  · have hm : ∀ w ∈ s.idxA, ¬ Hit v r T w := fun w hw hh => hx ⟨w, hw, hh⟩
    simp only [view, fold_miss hm, decide_eq_true_eq] at hv
    by_contra hne
    exact hx (hb.lost v r T hT (hb.bf v r hv) hne)

/-- What is right is present, for a row backfilled or not present at `B` with that value. -/
theorem view_complete {s : St} {B v r T : ℕ} (hb : Built s B) (hT : B ≤ T) (hR : rowAt s.rows r T = some v)
    (hd : r ∈ s.done ∨ rowAt s.rows r B ≠ some v) : view s v r T = true := by
  by_cases hx : ∃ w ∈ s.idxA, Hit v r T w
  · exact (hb.exact v r T hT hx).2 hR
  · have hm : ∀ w ∈ s.idxA, ¬ Hit v r T w := fun w hw hh => hx ⟨w, hw, hh⟩
    by_cases hB : rowAt s.rows r B = some v
    · have hdone : r ∈ s.done := hd.resolve_right (by simpa using hB)
      simpa [view, fold_miss hm] using hb.bd r v hdone hB
    · exact absurd (hb.gained v r T hT hB hR) hx

/-! ### Each action keeps it -/

theorem built_write {s : St} {B r₀ : ℕ} {v₀ : Option ℕ} (hrl : ∀ w ∈ s.rows, w.ts ≤ s.clock)
    (hb : Built s B) (hst : s.stage ≠ .none) : Built (exec c (.write r₀ v₀) s) B := by
  set t := s.clock + 1 with htdef
  set u := rowAt s.rows r₀ s.clock with hudef
  set ch := changes t r₀ u v₀ with hch
  have hidx : (exec c (.write r₀ v₀) s).idxA = s.idxA ++ ch := by simp [exec, hst, ch, t, u]
  have hrows : (exec c (.write r₀ v₀) s).rows = s.rows ++ [⟨t, r₀, v₀⟩] := rfl
  have hBt : B < t := Nat.lt_succ_of_le hb.le
  -- the new row versions
  have hR : ∀ r T, rowAt (s.rows ++ [⟨t, r₀, v₀⟩]) r T =
      if r₀ = r ∧ t ≤ T then v₀ else rowAt s.rows r T := fun r T => by rw [rowAt_snoc]
  have hRB : ∀ r, rowAt (s.rows ++ [⟨t, r₀, v₀⟩]) r B = rowAt s.rows r B := fun r => by
    rw [hR]; simp [Nat.not_le.2 hBt]
  have hRT : ∀ r T, t ≤ T → rowAt s.rows r T = rowAt s.rows r s.clock := fun r T hT =>
    rowAt_ge hrl (by omega) r
  have hchm : ∀ w ∈ ch, w.ts = t ∧ w.r = r₀ ∧ (u = some w.v ∨ v₀ = some w.v) := fun w hw => changes_mem hw
  -- versions of the change, when it touches `(v, r₀)`
  have tomb : ∀ v T, t ≤ T → u ≠ v₀ → u = some v → ∃ w ∈ ch, Hit v r₀ T w := fun v T hT hne hu =>
    ⟨⟨t, v, r₀, false⟩, by rw [hch]; unfold changes; rw [if_neg hne, hu]; simp, rfl, rfl, hT⟩
  have add : ∀ v T, t ≤ T → u ≠ v₀ → v₀ = some v → ∃ w ∈ ch, Hit v r₀ T w := fun v T hT hne hv =>
    ⟨⟨t, v, r₀, true⟩, by rw [hch]; unfold changes; rw [if_neg hne, hv]; cases u <;> simp, rfl, rfl, hT⟩
  have miss : ∀ v r T, ¬ (r₀ = r ∧ t ≤ T) → ∀ w ∈ ch, ¬ Hit v r T w := fun v r T hn w hw hh => by
    obtain ⟨h1, h2, -⟩ := hchm w hw
    exact hn ⟨h2 ▸ hh.2.1, h1 ▸ hh.2.2⟩
  have lift : ∀ {v r T}, (∃ w ∈ s.idxA, Hit v r T w) → ∃ w ∈ s.idxA ++ ch, Hit v r T w :=
    fun ⟨w, hw, hh⟩ => ⟨w, List.mem_append_left _ hw, hh⟩
  have mono : ∀ {v r T T'}, T ≤ T' → (∃ w ∈ s.idxA, Hit v r T w) → ∃ w ∈ s.idxA, Hit v r T' w :=
    fun hTT ⟨w, hw, h1, h2, h3⟩ => ⟨w, hw, h1, h2, le_trans h3 hTT⟩
  refine ⟨by simp [exec]; omega, ?_, ?_, ?_, ?_, ?_, ?_⟩
  · intro w hw
    rw [hidx] at hw
    rcases List.mem_append.1 hw with hw | hw
    · exact hb.after w hw
    · rw [(hchm w hw).1]; exact hBt
  · intro v r hv
    rw [hrows, hRB]
    exact hb.bf v r hv
  · intro r x hd hx
    rw [hrows, hRB] at hx
    exact hb.bd r x hd hx
  · intro v r T hT hB hne
    rw [hrows, hRB] at hB
    rw [hrows, hR] at hne
    rw [hidx]
    by_cases hc : r₀ = r ∧ t ≤ T
    · obtain ⟨rfl, htT⟩ := hc
      simp only [and_self, htT, ↓reduceIte] at hne
      by_cases hu : u = some v
      · obtain ⟨w, hw, hh⟩ := tomb v T htT (by rw [hu]; exact Ne.symm hne) hu
        exact ⟨w, List.mem_append_right _ hw, hh⟩
      · exact lift (mono (by omega) (hb.lost v r₀ s.clock hb.le hB hu))
    · rw [if_neg hc] at hne
      exact lift (hb.lost v r T hT hB hne)
  · intro v r T hT hB hR'
    rw [hrows, hRB] at hB
    rw [hrows, hR] at hR'
    rw [hidx]
    by_cases hc : r₀ = r ∧ t ≤ T
    · obtain ⟨rfl, htT⟩ := hc
      simp only [and_self, htT, ↓reduceIte] at hR'
      by_cases hu : u = some v
      · exact lift (mono (by omega) (hb.gained v r₀ s.clock hb.le hB hu))
      · obtain ⟨w, hw, hh⟩ := add v T htT (by rw [hR']; exact hu) hR'
        exact ⟨w, List.mem_append_right _ hw, hh⟩
    · rw [if_neg hc] at hR'
      exact lift (hb.gained v r T hT hB hR')
  · intro v r T hT hx
    have hview : view (exec c (.write r₀ v₀) s) v r T = ch.foldl (vstep v r T) (view s v r T) := by
      simp only [view, exec, if_neg hst, List.foldl_append]
      try rfl
    rw [hview, hrows, hR]
    by_cases hc : r₀ = r ∧ t ≤ T
    · obtain ⟨rfl, htT⟩ := hc
      simp only [and_self, htT, ↓reduceIte]
      rw [changes_fold htT]
      have hold : ∀ (hx' : ∃ w ∈ s.idxA, Hit v r₀ T w), view s v r₀ T = true ↔ u = some v := fun hx' => by
        rw [hb.exact v r₀ T hT hx', hRT r₀ T htT]
      by_cases hue : u = v₀
      · rw [if_pos hue]
        have hx' : ∃ w ∈ s.idxA, Hit v r₀ T w := by
          obtain ⟨w, hw, hh⟩ := hx
          rcases List.mem_append.1 (hidx ▸ hw) with hw | hw
          · exact ⟨w, hw, hh⟩
          · simp [ch, changes, hue] at hw
        rw [hold hx', hue]
      · rw [if_neg hue]
        by_cases hv : v₀ = some v
        · simp [hv]
        · rw [if_neg hv]
          by_cases hu : u = some v
          · simp [hu, hv]
          · rw [if_neg hu]
            have hx' : ∃ w ∈ s.idxA, Hit v r₀ T w := by
              obtain ⟨w, hw, hh⟩ := hx
              rcases List.mem_append.1 (hidx ▸ hw) with hw | hw
              · exact ⟨w, hw, hh⟩
              · obtain ⟨-, -, h3⟩ := hchm w hw
                rw [hh.1] at h3
                exact absurd h3 (by tauto)
            rw [hold hx']
            simp [hu, hv]
    · rw [if_neg hc, fold_miss (miss v r T hc)]
      have hx' : ∃ w ∈ s.idxA, Hit v r T w := by
        obtain ⟨w, hw, hh⟩ := hx
        rcases List.mem_append.1 (hidx ▸ hw) with hw | hw
        · exact ⟨w, hw, hh⟩
        · exact absurd hh (miss v r T hc w hw)
      exact hb.exact v r T hT hx'

theorem built_backfill {s : St} {B r₀ : ℕ} (hb : Built s B) (hst : s.stage = .building B) :
    Built (exec c (.backfill r₀) s) B := by
  by_cases hd : r₀ ∈ s.done
  · simpa [exec, hst, hd] using hb
  cases hx : rowAt s.rows r₀ B with
  | none =>
    have he : exec c (.backfill r₀) s = { s with done := r₀ :: s.done } := by simp [exec, hst, hd, hx]
    rw [he]
    refine ⟨hb.le, hb.after, hb.bf, ?_, hb.lost, hb.gained, ?_⟩
    · intro r x hr hrx
      rcases List.mem_cons.1 hr with rfl | hr
      · rw [hx] at hrx; simp at hrx
      · exact hb.bd r x hr hrx
    · intro v r T hT hx'
      have hx'' : ∃ w ∈ s.idxA, Hit v r T w := hx'
      simp only [view]
      rw [fold_indep hx'' _ (decide ((v, r) ∈ s.idxB))]
      exact hb.exact v r T hT hx''
  | some x =>
    have he : exec c (.backfill r₀) s = { s with done := r₀ :: s.done, idxB := s.idxB ++ [(x, r₀)] } := by
      simp [exec, hst, hd, hx]
    rw [he]
    refine ⟨hb.le, hb.after, ?_, ?_, hb.lost, hb.gained, ?_⟩
    · intro v r hv
      rcases List.mem_append.1 hv with hv | hv
      · exact hb.bf v r hv
      · simp only [List.mem_singleton, Prod.mk.injEq] at hv
        obtain ⟨rfl, rfl⟩ := hv
        exact hx
    · intro r y hr hry
      rcases List.mem_cons.1 hr with rfl | hr
      · rw [hx] at hry
        cases hry
        simp
      · exact List.mem_append_left _ (hb.bd r y hr hry)
    · intro v r T hT hx'
      have hx'' : ∃ w ∈ s.idxA, Hit v r T w := hx'
      simp only [view]
      rw [fold_indep hx'' _ (decide ((v, r) ∈ s.idxB))]
      exact hb.exact v r T hT hx''

theorem inv_exec {c : Cfg} {s : St} (h : Inv c s) (a : Act) : Inv c (exec c a s) := by
  cases a with
  | write r₀ v₀ =>
    refine ⟨?_, ?_, ?_, ?_, ?_, ?_⟩
    · intro w hw
      simp only [exec, List.mem_append, List.mem_singleton] at hw
      rcases hw with hw | rfl
      · exact Nat.le_succ_of_le (h.rows_le w hw)
      · simp [exec]
    · intro w hw
      simp only [exec] at hw
      split_ifs at hw
      · exact Nat.le_succ_of_le (h.idx_le w hw)
      · rcases List.mem_append.1 hw with hw | hw
        · exact Nat.le_succ_of_le (h.idx_le w hw)
        · simp [(changes_mem hw).1, exec]
    · intro hs
      simp only [exec] at hs ⊢
      simpa [hs] using h.fresh hs
    · intro B hB
      have hst : s.stage ≠ .none := by intro hn; simp [exec, hn, Stage.base] at hB
      exact built_write h.rows_le (h.built B (by simpa [exec] using hB)) hst
    · intro B P hs
      obtain ⟨h1, h2, h3⟩ := h.pub B P (by simpa [exec] using hs)
      refine ⟨h1, by simp [exec]; omega, fun hw w hwm hwB => ?_⟩
      simp only [exec, List.mem_append, List.mem_singleton] at hwm
      rcases hwm with hwm | rfl
      · exact h3 hw w hwm hwB
      · have := (h.built B (by simp [exec] at hs; simp [hs, Stage.base])).le
        simp at hwB
        omega
    · intro T hT
      obtain ⟨B, P, hs, h1, h2⟩ := h.served T (by simpa [exec] using hT)
      exact ⟨B, P, by simp [exec, hs], h1, by simp [exec]; omega⟩
  | addIndex =>
    by_cases hs : s.stage = .none
    · obtain ⟨hA, hB, hD⟩ := h.fresh hs
      have he : exec c .addIndex s = { s with clock := s.clock + 1, stage := .building (s.clock + 1) } := by
        simp [exec, hs]
      rw [he]
      refine ⟨fun w hw => Nat.le_succ_of_le (h.rows_le w hw), by simp [hA], by simp, ?_, by simp, ?_⟩
      · intro B hB
        simp only [Stage.base, Option.some.injEq] at hB
        subst hB
        have hge : ∀ r T, s.clock + 1 ≤ T → rowAt s.rows r T = rowAt s.rows r s.clock := fun r T hT =>
          rowAt_ge h.rows_le (by omega) r
        refine ⟨le_refl _, by simp [hA], by simp [hB], by simp [hD], ?_, ?_, by simp [hA]⟩
        · intro v r T hT hb hne
          rw [hge r T hT, ← hge r (s.clock + 1) le_rfl] at hne
          exact absurd hb hne
        · intro v r T hT hb hne
          rw [hge r T hT, ← hge r (s.clock + 1) le_rfl] at hne
          exact absurd hne hb
      · intro T hT
        obtain ⟨B, P, hs', -⟩ := h.served T hT
        rw [hs] at hs'
        cases hs'
    · simpa [exec, hs] using h
  | backfill r₀ =>
    cases hs : s.stage with
    | building B =>
      have hb := h.built B (by simp [hs, Stage.base])
      have hbf := built_backfill (c := c) (r₀ := r₀) hb hs
      by_cases hd : r₀ ∈ s.done
      · simpa [exec, hs, hd] using h
      refine ⟨?_, ?_, ?_, ?_, ?_, ?_⟩ <;> simp only [exec, hs, hd, if_false]
      · exact h.rows_le
      · exact h.idx_le
      · simp
      · intro B' hB'
        simp only [Stage.base, Option.some.injEq] at hB'
        subst hB'
        simpa [exec, hs, hd] using hbf
      · simp
      · intro T hT
        obtain ⟨B, P, hs', -⟩ := h.served T hT
        rw [hs] at hs'
        cases hs'
    | none => simpa [exec, hs] using h
    | published B P => simpa [exec, hs] using h
  | publish =>
    cases hs : s.stage with
    | building B =>
      have hb := h.built B (by simp [hs, Stage.base])
      by_cases hok : (!c.waitBackfill || s.rows.all (fun w => !decide (w.ts ≤ B) || decide (w.r ∈ s.done))) = true
      · have he : exec c .publish s = { s with clock := s.clock + 1, stage := .published B (s.clock + 1) } := by
          simp only [exec, hs]
          rw [if_pos hok]
        rw [he]
        refine ⟨fun w hw => Nat.le_succ_of_le (h.rows_le w hw), fun w hw => Nat.le_succ_of_le (h.idx_le w hw),
          by simp, ?_, ?_, ?_⟩
        · intro B' hB'
          simp only [Stage.base, Option.some.injEq] at hB'
          subst hB'
          exact ⟨Nat.le_succ_of_le hb.le, hb.after, hb.bf, hb.bd, hb.lost, hb.gained, hb.exact⟩
        · intro B' P' he'
          simp only [Stage.published.injEq] at he'
          obtain ⟨rfl, rfl⟩ := he'
          refine ⟨Nat.lt_succ_of_le hb.le, le_rfl, fun hw w hwm hwB => ?_⟩
          simp only [hw, Bool.not_true, Bool.false_or, List.all_eq_true, Bool.or_eq_true, Bool.not_eq_true',
            decide_eq_false_iff_not, decide_eq_true_eq] at hok
          exact (hok w hwm).resolve_left (not_not.2 hwB)
        · intro T hT
          obtain ⟨B', P', hs', -⟩ := h.served T hT
          rw [hs] at hs'
          cases hs'
      · simpa [exec, hs, hok] using h
    | none => simpa [exec, hs] using h
    | published B P => simpa [exec, hs] using h
  | read T =>
    cases hs : s.stage with
    | published B P =>
      by_cases hok : P ≤ T ∧ T ≤ s.clock
      · have he : exec c (.read T) s = { s with served := T :: s.served } := by simp [exec, hs, hok]
        rw [he]
        refine ⟨h.rows_le, h.idx_le, h.fresh, fun B' hB' => ?_, h.pub, ?_⟩
        · have hb := h.built B' hB'
          exact ⟨hb.le, hb.after, hb.bf, hb.bd, hb.lost, hb.gained, hb.exact⟩
        intro T' hT'
        rcases List.mem_cons.1 hT' with rfl | hT'
        · exact ⟨B, P, hs, hok.1, hok.2⟩
        · exact h.served T' hT'
      · simpa [exec, hs, hok] using h
    | none => simpa [exec, hs] using h
    | building B => simpa [exec, hs] using h

theorem inv_init (c : Cfg) : Inv c St.init :=
  ⟨by simp [St.init], by simp [St.init], fun _ => by simp [St.init], fun B h => by simp [St.init, Stage.base] at h,
    fun B P h => by simp [St.init] at h, by simp [St.init]⟩

theorem inv {c : Cfg} {s : St} (h : Reach c s) : Inv c s := by
  induction h with
  | init => exact inv_init c
  | step a _ ih => exact inv_exec ih a

/-! ## Results -/

/-- **The index is exact once public (slice-2 §7.7).** If publication waits for the backfill, then at every
timestamp at or above the publication, an entry `(v, r)` is present exactly when row `r` has value `v`. -/
theorem backfill_exact {c : Cfg} {s : St} (hw : c.waitBackfill = true) (h : Reach c s) {B P T : ℕ}
    (hs : s.stage = .published B P) (hT : P ≤ T) (v r : ℕ) :
    view s v r T = true ↔ rowAt s.rows r T = some v := by
  have hi := inv h
  have hb := hi.built B (by simp [hs, Stage.base])
  obtain ⟨hBP, -, hdone⟩ := hi.pub B P hs
  have hBT : B ≤ T := by omega
  refine ⟨view_sound hb hBT, fun hR => view_complete hb hBT hR ?_⟩
  by_cases hd : r ∈ s.done
  · exact .inl hd
  · refine .inr ?_
    rw [rowAt_none fun w hwm hwr => ?_]
    · simp
    · by_contra hle
      exact hd (hwr ▸ hdone hw w hwm (Nat.le_of_not_lt hle))

/-- **Index reads are exact.** Every index read served was at or above the publication, and the index at its
timestamp is exactly the rows at it. -/
theorem index_reads_exact {c : Cfg} {s : St} (hw : c.waitBackfill = true) (h : Reach c s) :
    ∀ T ∈ s.served, (∃ B P, s.stage = .published B P ∧ P ≤ T) ∧
      ∀ v r, view s v r T = true ↔ rowAt s.rows r T = some v := by
  intro T hT
  obtain ⟨B, P, hs, hPT, -⟩ := (inv h).served T hT
  exact ⟨⟨B, P, hs, hPT⟩, backfill_exact hw h hs hPT⟩

theorem rowAt_exec {c : Cfg} {s : St} (a : Act) {T : ℕ} (hT : T ≤ s.clock) (r : ℕ) :
    rowAt (exec c a s).rows r T = rowAt s.rows r T := by
  cases a with
  | write r₀ v₀ =>
    simp only [exec]
    rw [rowAt_snoc]
    have : ¬ s.clock + 1 ≤ T := by omega
    simp [this]
  | addIndex => simp only [exec]; split_ifs <;> rfl
  | backfill r₀ => simp only [exec]; split <;> (try split_ifs) <;> rfl
  | publish => simp only [exec]; split <;> (try split_ifs) <;> rfl
  | read T' => simp only [exec]; split <;> (try split_ifs) <;> rfl

theorem clock_exec (c : Cfg) (s : St) (a : Act) : s.clock ≤ (exec c a s).clock := by
  cases a <;> simp only [exec] <;> (try split) <;> (try split_ifs) <;> simp

theorem served_mono {c : Cfg} {s : St} (a : Act) {T : ℕ} (hT : T ∈ s.served) : T ∈ (exec c a s).served := by
  cases a <;> simp only [exec] <;> (try split) <;> (try split_ifs) <;> simp [hT]

/-- **Served index reads are stable.** What the index holds at a served read's timestamp never changes. -/
theorem served_stable {c : Cfg} {s : St} (hw : c.waitBackfill = true) (h : Reach c s) {T : ℕ}
    (hT : T ∈ s.served) (as : List Act) (v r : ℕ) : view (run c s as) v r T = view s v r T := by
  have hle : T ≤ s.clock := by obtain ⟨_, _, _, _, h2⟩ := (inv h).served T hT; exact h2
  have key : ∀ (as : List Act) (s' : St), Reach c s' → T ≤ s'.clock → T ∈ s'.served →
      rowAt (run c s' as).rows r T = rowAt s'.rows r T ∧ T ∈ (run c s' as).served := by
    intro as
    induction as with
    | nil => intro s' _ _ hm; exact ⟨rfl, hm⟩
    | cons a as ih =>
      intro s' hs' hT' hm
      obtain ⟨h1, h2⟩ := ih (exec c a s') (hs'.step a) (le_trans hT' (clock_exec c s' a)) (served_mono a hm)
      exact ⟨h1.trans (rowAt_exec (c := c) a hT' r), h2⟩
  obtain ⟨hrow, hmem⟩ := key as s h hle hT
  have e1 := ((index_reads_exact hw (reach_run h as)) T hmem).2 v r
  have e2 := ((index_reads_exact hw h) T hT).2 v r
  rw [hrow] at e1
  exact Bool.eq_iff_iff.2 (e1.trans e2.symm)

/-! ## Publishing early -/

namespace Early

def eager : Cfg := { waitBackfill := false }

/-- Row `0` gets value `5`; the index is added at `2` and published at `3` with no backfill; a read at `3`. -/
def missed : St := run eager St.init [.write 0 (some 5), .addIndex, .publish, .read 3]

/-- **Publishing before the backfill misses a row.** The read at `3` is served, row `0` has value `5`, and the
index has no entry for it. -/
theorem early_publish_misses :
    3 ∈ missed.served ∧ rowAt missed.rows 0 3 = some 5 ∧ view missed 5 0 3 = false := by
  decide

end Early

end Knowledge.Backfill
