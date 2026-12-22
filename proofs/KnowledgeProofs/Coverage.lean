import KnowledgeProofs.References
import KnowledgeProofs.Feed

/-!
# Knowledge engine: coverage of an asynchronous embedding version

Slice 6 (`docs/plans/slice-6-priority-and-embedders.md`, §6.4 to §6.6) fills an embedding version after its
entities are written. An embedder outside the engine takes an entity's source fields, runs its model, and commits
the vector later. The engine tracks which entities still lack their current vector, and reports the version as
**covered to `C`**. This file proves what that report promises.

An entity's source fields are its row (`rowIn`, as in `KnowledgeProofs/References.lean`), and the vector's value is
the source fields it was computed from. A vector is **current** if they are the entity's own.

* `vector_matches`: a vector committed under the rules of `Embeds` (the digest matched at the engine's snapshot,
  and the commit guards the entity's row) was computed from the entity's sources as they are at the vector's commit
  timestamp. No change to the commit protocol is needed: this is `guards_hold`.
* `coverage_sound`: if the tracker at position `A` reports `C`, then in every snapshot at or above `A`, taken in
  any later state, an entity without its current vector had its sources written, or its vector removed, after `C`.
  `covered_current` is the same from the reader's side: what has not changed since `C` is current.
* `coverage_rises`: no step of the tracker lowers its report, scans included.
* `late_vector_unseen`: a read at `T` misses the vector of an edit at or before `T`, though the version has since
  become covered beyond `T`. So waiting for coverage helps only a snapshot not yet taken.

## Choices the model makes

* A digest stands for the source fields themselves, so two sources with one digest are the same here. The engine's
  digest is 64 bits, and a collision would leave a stale vector counted as current.
* The tracker is a relation, `Step`, one constructor for each thing it does: follow the next applied commit, move to
  a watermark, scan the next entity, end a scan, or start one again when more is pending than its bound.
* A scan reads the rows at the tracker's own position. Entities are scanned in the order of their numbers.
* Timestamps are natural numbers, so "just below `t`" is `t - 1`, and an entity that a scan finds pending counts as
  pending since `0`, which holds coverage at `0`.
-/

namespace Knowledge

/-! ## Current vectors -/

/-- Entity `r` has nothing to embed, or its vector is of its sources as they are. -/
def Current (src vec : Body) (l : List Entry) (r : ℕ) : Prop :=
  rowIn src l r = none ∨ rowIn vec l r = rowIn src l r

instance (src vec : Body) (l : List Entry) (r : ℕ) : Decidable (Current src vec l r) := by
  unfold Current; infer_instance

/-- `e` can leave `r` without its current vector: it writes `r`'s sources, or removes its vector. -/
def Unsettles (src vec : Body) (e : Entry) (r : ℕ) : Prop :=
  (src e).lookup r ≠ none ∨ (vec e).lookup r = some none

/-- Every vector `e` writes, after `P`, is of its entity's sources as `e` leaves them. -/
def Matches (src vec : Body) (P : List Entry) (e : Entry) : Prop :=
  ∀ r d, (vec e).lookup r = some (some d) → rowIn src (P ++ [e]) r = some d

/-- The rules for an entry appended after `P`: it writes the row key of each entity whose sources it writes, and
each vector's digest matched in its view (its snapshot, and its own writes), with the entity's row guarded. -/
structure Embeds (row : ℕ → Key) (src vec : Body) (P : List Entry) (e : Entry) : Prop where
  writes_row : ∀ r v, (src e).lookup r = some v → row r ∈ e.writes
  digest : ∀ r d, (vec e).lookup r = some (some d) → rowIn src (view P e) r = some d
  guard : ∀ r d, (vec e).lookup r = some (some d) → e.guards.any (·.covers (row r)) = true

/-- A vector whose digest matched in its view still matches when its commit is appended, if its guards held. -/
theorem matches_of_guard {row : ℕ → Key} {src vec : Body} {P : List Entry} {e : Entry}
    (hP : ∀ d ∈ P, ∀ r v, (src d).lookup r = some v → row r ∈ d.writes) (hwf : Embeds row src vec P e)
    (hg : ∀ d ∈ P, guarded e.guards d.writes = true → d.ts ≤ e.snapshot) : Matches src vec P e := by
  intro r v hv
  have hd := hwf.digest r v hv
  simp only [view] at hd
  rw [rowIn_snoc] at hd ⊢
  cases hs : (src e).lookup r with
  | some w => simpa [apply1, hs] using hd
  | none =>
    simp only [apply1, hs] at hd ⊢
    by_cases heq : rowIn src P r = rowIn src (P.filter (fun a => decide (a.ts ≤ e.snapshot))) r
    · rw [heq]; exact hd
    · obtain ⟨d, hdP, hpd, hdl⟩ := rowIn_filter src _ r P heq
      have hlt : e.snapshot < d.ts := by simpa using hpd
      have hgd : guarded e.guards d.writes = true := by
        simp only [guarded, List.any_eq_true]
        exact ⟨_, hP d hdP r _ hdl, List.any_eq_true.1 (hwf.guard r v hv)⟩
      have := hg d hdP hgd
      omega

/-- Every entry of `l` follows the rules for vectors, against the entries before it. -/
def AllEmbed (row : ℕ → Key) (src vec : Body) (l : List Entry) : Prop :=
  ∀ P e Q, l = P ++ e :: Q → Embeds row src vec P e

/-- Every vector in `l` matched its entity's sources when it was appended. -/
def AllMatch (src vec : Body) (l : List Entry) : Prop := ∀ P e Q, l = P ++ e :: Q → Matches src vec P e

theorem AllMatch.left {src vec : Body} {l l' : List Entry} (h : AllMatch src vec (l ++ l')) : AllMatch src vec l :=
  fun P e Q hl => h P e (Q ++ l') (by simp [hl])

theorem allMatch {cfg : Config} {s : State} (h : Reach cfg s) {row : ℕ → Key} {src vec : Body}
    (hwf : AllEmbed row src vec s.log) : AllMatch src vec s.log := by
  intro P e Q hl
  have hg := (guards_hold h).sublist (List.sublist_append_left s.log s.inflight)
  rw [hl, List.pairwise_append] at hg
  refine matches_of_guard (fun d hd r v hv => ?_) (hwf P e Q hl) (fun d hd => hg.2.2 d hd e (by simp))
  obtain ⟨P₁, P₂, hP⟩ := List.append_of_mem hd
  exact (hwf P₁ d (P₂ ++ e :: Q) (by simp [hl, hP])).writes_row r v hv

/-! ## Snapshots of an ordered log -/

/-- The entries a read at `T` sees. -/
def upTo (l : List Entry) (T : Ts) : List Entry := l.filter (fun a => decide (a.ts ≤ T))

/-- In a log in timestamp order, a snapshot is a prefix, and everything after it is above it. -/
theorem upTo_split {l : List Entry} (h : l.Pairwise (fun a b => a.ts < b.ts)) (T : Ts) :
    ∃ Q, l = upTo l T ++ Q ∧ ∀ e ∈ Q, T < e.ts := by
  induction l with
  | nil => exact ⟨[], by simp [upTo], by simp⟩
  | cons a l ih =>
    obtain ⟨hal, hl⟩ := List.pairwise_cons.1 h
    by_cases ha : a.ts ≤ T
    · obtain ⟨Q, hQ, hQT⟩ := ih hl
      refine ⟨Q, ?_, hQT⟩
      have : upTo (a :: l) T = a :: upTo l T := by simp [upTo, ha]
      rw [this, List.cons_append, ← hQ]
    · have hall : ∀ e ∈ a :: l, T < e.ts := by
        intro e he
        rcases List.mem_cons.1 he with rfl | he
        · omega
        · have := hal e he; omega
      refine ⟨a :: l, ?_, hall⟩
      have : upTo (a :: l) T = [] :=
        List.filter_eq_nil_iff.2 fun e he => by simpa using hall e he
      rw [this, List.nil_append]

/-- **A vector is of its entity's sources at its commit timestamp.** -/
theorem vector_matches {cfg : Config} {s : State} (hp : cfg.honourPast = false) (h : Reach cfg s)
    {row : ℕ → Key} {src vec : Body} (hwf : AllEmbed row src vec s.log) {e : Entry} (he : e ∈ s.log)
    {r : ℕ} {d : List ℕ} (hv : (vec e).lookup r = some (some d)) : rowIn src (upTo s.log e.ts) r = some d := by
  obtain ⟨P, Q, hl⟩ := List.append_of_mem he
  have hord := (log_ordered hp h).sublist (List.sublist_append_left s.log s.inflight)
  have hup : upTo s.log e.ts = P ++ [e] := by
    rw [hl] at hord ⊢
    obtain ⟨-, hQ, hPQ⟩ := List.pairwise_append.1 hord
    have h1 : P.filter (fun a => decide (a.ts ≤ e.ts)) = P := List.filter_eq_self.2 fun a ha => by
      simpa using (hPQ a ha e (by simp)).le
    have h2 : Q.filter (fun a => decide (a.ts ≤ e.ts)) = [] := List.filter_eq_nil_iff.2 fun a ha => by
      simpa using (List.pairwise_cons.1 hQ).1 a ha
    simp [upTo, List.filter_append, h1, h2]
  rw [hup]
  exact allMatch h hwf P e Q hl r d hv

/-! ## What unsettles an entity -/

/-- One entry: an entity without its current vector afterwards had none before, or the entry unsettled it. -/
theorem noncurrent_snoc {src vec : Body} {P : List Entry} {e : Entry} (hm : Matches src vec P e) {r : ℕ}
    (h : ¬ Current src vec (P ++ [e]) r) : ¬ Current src vec P r ∨ Unsettles src vec e r := by
  cases hs : (src e).lookup r with
  | some w => exact Or.inr (Or.inl (by simp [hs]))
  | none =>
    cases hv : (vec e).lookup r with
    | none => exact Or.inl (by simpa [Current, rowIn_snoc, apply1, hs, hv] using h)
    | some w =>
      cases w with
      | none => exact Or.inr (Or.inr hv)
      | some d =>
        refine absurd (Or.inr ?_) h
        rw [hm r d hv, rowIn_snoc]
        simp [apply1, hv]

/-- Any entries: likewise. -/
theorem noncurrent_append {src vec : Body} {P Q : List Entry} (hm : AllMatch src vec (P ++ Q)) {r : ℕ}
    (h : ¬ Current src vec (P ++ Q) r) : ¬ Current src vec P r ∨ ∃ e ∈ Q, Unsettles src vec e r := by
  induction Q using List.reverseRecOn with
  | nil => exact Or.inl (by simpa using h)
  | append_singleton Q e ih =>
    rw [← List.append_assoc] at h hm
    rcases noncurrent_snoc (hm (P ++ Q) e [] rfl) h with h | h
    · rcases ih hm.left h with h | ⟨e', he', h⟩
      · exact Or.inl h
      · exact Or.inr ⟨e', by simp [he'], h⟩
    · exact Or.inr ⟨e, by simp, h⟩

/-! ## The tracker -/

/-- The tracker of one asynchronous version. -/
structure Tracker where
  /-- The applied commits it has followed: the rows and vectors, as it knows them. -/
  rows : List Entry
  /-- Its position: it has followed everything at or below it. -/
  pos : Ts
  /-- The entities it knows to be pending, each since when. -/
  pending : List (ℕ × Ts)
  /-- A scan in progress has reached this entity; `none` when no scan is in progress. -/
  scan : Option ℕ
  /-- What it reported before the last scan began. -/
  floor : Ts

/-- Whether the tracker answers for entity `r` yet, or leaves it for the scan to reach. -/
def Tracker.tracked (t : Tracker) (r : ℕ) : Bool :=
  match t.scan with
  | none => true
  | some m => decide (r < m)

/-- The largest timestamp at most the position and below every pending entity's since. -/
def below (pending : List (ℕ × Ts)) (pos : Ts) : Ts := pending.foldr (fun p m => min (p.2 - 1) m) pos

/-- **Covered to:** what the tracker reports. During a scan it stays where it was. -/
def Tracker.covered (t : Tracker) : Ts :=
  match t.scan with
  | none => max t.floor (below t.pending t.pos)
  | some _ => t.floor

/-- The entities an entry names. -/
def named (src vec : Body) (e : Entry) : List ℕ := (src e).map Prod.fst ++ (vec e).map Prod.fst

/-- The pending list after `e`: whoever is current now is dropped; whoever `e` left without a current vector is
pending since `e`, unless it was pending already. -/
def Tracker.follow (src vec : Body) (t : Tracker) (e : Entry) : List (ℕ × Ts) :=
  t.pending.filter (fun p => decide (¬ Current src vec (t.rows ++ [e]) p.1)) ++
    ((named src vec e).filter (fun r => t.tracked r && decide (¬ Current src vec (t.rows ++ [e]) r) &&
      decide (r ∉ t.pending.map Prod.fst))).map (·, e.ts)

/-- What the tracker does. -/
inductive Step (src vec : Body) : Tracker → Tracker → Prop
  /-- Follow the next applied commit. -/
  | follow (t : Tracker) (e : Entry) (hts : t.pos < e.ts) (hm : Matches src vec t.rows e) :
      Step src vec t { t with rows := t.rows ++ [e], pos := e.ts, pending := t.follow src vec e }
  /-- Move to an applied watermark with nothing more at or below it. -/
  | advance (t : Tracker) (A : Ts) (hA : t.pos ≤ A) : Step src vec t { t with pos := A }
  /-- Scan the next entity. -/
  | scan (t : Tracker) (m : ℕ) (hm : t.scan = some m) :
      Step src vec t { t with
        scan := some (m + 1)
        pending := if Current src vec t.rows m then t.pending else (m, 0) :: t.pending }
  /-- The scan has passed the last entity. -/
  | finish (t : Tracker) (m : ℕ) (hm : t.scan = some m) (hlast : ∀ r, m ≤ r → rowIn src t.rows r = none) :
      Step src vec t { t with scan := none }
  /-- More is pending than the bound: forget it, and scan again. -/
  | rescan (t : Tracker) : Step src vec t { t with pending := [], scan := some 0, floor := t.covered }

/-- The trackers that can come about: one starts on a log it finds, reporting nothing, with a scan to do. -/
inductive Tracks (src vec : Body) : Tracker → Prop
  | start (l : List Entry) (A : Ts) (hts : ∀ e ∈ l, 0 < e.ts ∧ e.ts ≤ A) (hm : AllMatch src vec l) :
      Tracks src vec ⟨l, A, [], some 0, 0⟩
  | step {t t' : Tracker} : Tracks src vec t → Step src vec t t' → Tracks src vec t'

theorem below_cons (p : ℕ × Ts) (l : List (ℕ × Ts)) (A : Ts) : below (p :: l) A = min (p.2 - 1) (below l A) := rfl

theorem below_le_pos (l : List (ℕ × Ts)) (A : Ts) : below l A ≤ A := by
  induction l with
  | nil => exact le_refl _
  | cons p l ih => rw [below_cons]; omega

theorem below_le {l : List (ℕ × Ts)} {A : Ts} {p : ℕ × Ts} (hp : p ∈ l) : below l A ≤ p.2 - 1 := by
  induction l with
  | nil => simp at hp
  | cons q l ih =>
    rw [below_cons]
    rcases List.mem_cons.1 hp with rfl | h
    · omega
    · have := ih h; omega

theorem le_below {l : List (ℕ × Ts)} {A C : Ts} (hA : C ≤ A) (h : ∀ p ∈ l, C ≤ p.2 - 1) : C ≤ below l A := by
  induction l with
  | nil => exact hA
  | cons q l ih =>
    rw [below_cons]
    exact le_min (h q List.mem_cons_self) (ih fun p hp => h p (List.mem_cons_of_mem _ hp))

/-- **Coverage rises.** No step of the tracker lowers what it reports. -/
theorem coverage_rises {src vec : Body} {t t' : Tracker} (h : Step src vec t t') : t.covered ≤ t'.covered := by
  cases h with
  | follow e hts hm =>
    simp only [Tracker.covered]
    split
    · refine max_le_max (le_refl _) (le_below ((below_le_pos _ _).trans hts.le) fun p hp => ?_)
      rcases List.mem_append.1 hp with hp | hp
      · exact below_le (List.mem_filter.1 hp).1
      · obtain ⟨r, -, rfl⟩ := List.mem_map.1 hp
        have := below_le_pos t.pending t.pos
        simp only
        omega
    · exact le_refl _
  | advance A hA =>
    simp only [Tracker.covered]
    split
    · exact max_le_max (le_refl _) (le_below ((below_le_pos _ _).trans hA) fun p hp => below_le hp)
    · exact le_refl _
  | scan m hm => simp [Tracker.covered, hm]
  | finish m hm hlast => simp [Tracker.covered, hm]
  | rescan => simp [Tracker.covered]

/-- What every tracker keeps. -/
structure TrackInv (src vec : Body) (t : Tracker) : Prop where
  stamps : ∀ e ∈ t.rows, 0 < e.ts ∧ e.ts ≤ t.pos
  matched : AllMatch src vec t.rows
  /-- Every entity it answers for that lacks its current vector is pending. -/
  complete : ∀ r, t.tracked r = true → ¬ Current src vec t.rows r → ∃ since, (r, since) ∈ t.pending
  /-- An entity pending since a commit was unsettled then or later. -/
  since : ∀ p ∈ t.pending, p.2 = 0 ∨ ∃ e ∈ t.rows, p.2 ≤ e.ts ∧ Unsettles src vec e p.1
  /-- What it reported before the scan still holds. -/
  floor : ∀ r, ¬ Current src vec t.rows r → ∃ e ∈ t.rows, t.floor < e.ts ∧ Unsettles src vec e r
  floor_le : t.floor ≤ t.pos

/-- Whoever lacks a current vector was unsettled by some entry. -/
theorem unsettled {src vec : Body} {l : List Entry} (hm : AllMatch src vec l) {r : ℕ}
    (h : ¬ Current src vec l r) : ∃ e ∈ l, Unsettles src vec e r := by
  rcases noncurrent_append (P := []) (Q := l) hm h with h | h
  · exact absurd (Or.inl rfl) h
  · exact h

theorem TrackInv.covered_le {src vec : Body} {t : Tracker} (h : TrackInv src vec t) : t.covered ≤ t.pos := by
  unfold Tracker.covered
  split
  · exact max_le h.floor_le (below_le_pos _ _)
  · exact h.floor_le

/-- What the tracker reports holds of the rows it has followed. -/
theorem TrackInv.report {src vec : Body} {t : Tracker} (h : TrackInv src vec t) {r : ℕ}
    (hr : ¬ Current src vec t.rows r) : ∃ e ∈ t.rows, t.covered < e.ts ∧ Unsettles src vec e r := by
  cases hs : t.scan with
  | some m => simpa [Tracker.covered, hs] using h.floor r hr
  | none =>
    simp only [Tracker.covered, hs]
    rcases max_choice t.floor (below t.pending t.pos) with hc | hc <;> rw [hc]
    · exact h.floor r hr
    · obtain ⟨since, hmem⟩ := h.complete r (by simp [Tracker.tracked, hs]) hr
      have hle : below t.pending t.pos ≤ since - 1 := below_le hmem
      rcases h.since _ hmem with h0 | ⟨e, he, hse, hu⟩
      · obtain ⟨e, he, hu⟩ := unsettled h.matched hr
        have := (h.stamps e he).1
        simp only at h0
        exact ⟨e, he, by omega, hu⟩
      · have := (h.stamps e he).1
        simp only at hse
        exact ⟨e, he, by omega, hu⟩

theorem lookup_ne_none_mem {l : List (ℕ × Val)} {r : ℕ} {v : Val} (h : l.lookup r = some v) :
    r ∈ l.map Prod.fst := by
  induction l with
  | nil => simp at h
  | cons p l ih =>
    obtain ⟨a, b⟩ := p
    by_cases hr : r = a
    · simp [hr]
    · rw [List.lookup_cons] at h
      have : (r == a) = false := by simpa using hr
      simp only [this] at h
      simp only [List.map_cons, List.mem_cons]
      exact Or.inr (ih h)

theorem unsettles_named {src vec : Body} {e : Entry} {r : ℕ} (h : Unsettles src vec e r) :
    r ∈ named src vec e := by
  simp only [named, List.mem_append]
  rcases h with h | h
  · obtain ⟨v, hv⟩ := Option.ne_none_iff_exists'.1 h
    exact Or.inl (lookup_ne_none_mem hv)
  · exact Or.inr (lookup_ne_none_mem h)

theorem allMatch_snoc {src vec : Body} {l : List Entry} {e : Entry} (hl : AllMatch src vec l)
    (he : Matches src vec l e) : AllMatch src vec (l ++ [e]) := by
  intro P x Q h
  rcases List.eq_nil_or_concat Q with rfl | ⟨Q', y, rfl⟩
  · obtain ⟨rfl, hx⟩ := List.append_inj' h rfl
    simp only [List.cons.injEq, and_true] at hx
    exact hx ▸ he
  · have h' : l ++ [e] = (P ++ x :: Q') ++ [y] := by simpa using h
    obtain ⟨rfl, -⟩ := List.append_inj' h' rfl
    exact hl P x Q' rfl

theorem trackInv {src vec : Body} {t : Tracker} (h : Tracks src vec t) : TrackInv src vec t := by
  induction h with
  | start l A hts hm =>
    refine ⟨hts, hm, by simp [Tracker.tracked], by simp, fun r hr => ?_, Nat.zero_le _⟩
    obtain ⟨e, he, hu⟩ := unsettled hm hr
    exact ⟨e, he, (hts e he).1, hu⟩
  | step _ hstep ih =>
    rename_i t t' _
    cases hstep with
    | follow e hts hm =>
      refine ⟨?_, allMatch_snoc ih.matched hm, ?_, ?_, ?_, ih.floor_le.trans hts.le⟩
      · intro x hx
        rcases List.mem_append.1 hx with hx | hx
        · exact ⟨(ih.stamps x hx).1, (ih.stamps x hx).2.trans hts.le⟩
        · simp only [List.mem_singleton] at hx
          subst hx
          exact ⟨lt_of_le_of_lt (Nat.zero_le _) hts, le_refl _⟩
      · intro r htr hr
        change t.tracked r = true at htr
        change ¬ Current src vec (t.rows ++ [e]) r at hr
        change ∃ since, (r, since) ∈ t.follow src vec e
        by_cases hp : r ∈ t.pending.map Prod.fst
        · obtain ⟨⟨r', since⟩, hmem, rfl⟩ := List.mem_map.1 hp
          exact ⟨since, List.mem_append_left _ (List.mem_filter.2 ⟨hmem, by simpa using hr⟩)⟩
        · have hu : Unsettles src vec e r := by
            rcases noncurrent_snoc hm hr with h | h
            · obtain ⟨since, hmem⟩ := ih.complete r htr h
              exact absurd (List.mem_map.2 ⟨_, hmem, rfl⟩) hp
            · exact h
          refine ⟨e.ts, List.mem_append_right _ (List.mem_map.2 ⟨r, List.mem_filter.2 ⟨unsettles_named hu, ?_⟩, rfl⟩)⟩
          simp only [Bool.and_eq_true, decide_eq_true_eq]
          exact ⟨⟨htr, hr⟩, hp⟩
      · intro p hp
        change p ∈ t.follow src vec e at hp
        change p.2 = 0 ∨ ∃ x ∈ t.rows ++ [e], p.2 ≤ x.ts ∧ Unsettles src vec x p.1
        rcases List.mem_append.1 hp with hp | hp
        · rcases ih.since p (List.mem_filter.1 hp).1 with h0 | ⟨x, hx, h1, h2⟩
          · exact Or.inl h0
          · exact Or.inr ⟨x, List.mem_append_left _ hx, h1, h2⟩
        · obtain ⟨r, hr, rfl⟩ := List.mem_map.1 hp
          have hr := (List.mem_filter.1 hr).2
          simp only [Bool.and_eq_true, decide_eq_true_eq] at hr
          obtain ⟨⟨htr, hnc⟩, hnp⟩ := hr
          refine Or.inr ⟨e, by simp, le_refl _, ?_⟩
          rcases noncurrent_snoc hm hnc with h | h
          · obtain ⟨since, hmem⟩ := ih.complete r htr h
            exact absurd (List.mem_map.2 ⟨_, hmem, rfl⟩) hnp
          · exact h
      · intro r hr
        rcases noncurrent_snoc hm hr with h | h
        · obtain ⟨x, hx, h1, h2⟩ := ih.floor r h
          exact ⟨x, List.mem_append_left _ hx, h1, h2⟩
        · exact ⟨e, by simp, lt_of_le_of_lt ih.floor_le hts, h⟩
    | advance A hA =>
      exact ⟨fun e he => ⟨(ih.stamps e he).1, (ih.stamps e he).2.trans hA⟩, ih.matched, ih.complete, ih.since,
        ih.floor, ih.floor_le.trans hA⟩
    | scan m hm =>
      refine ⟨ih.stamps, ih.matched, ?_, ?_, ih.floor, ih.floor_le⟩
      · intro r htr hr
        simp only [Tracker.tracked, decide_eq_true_eq] at htr
        change ¬ Current src vec t.rows r at hr
        change ∃ since, (r, since) ∈ if Current src vec t.rows m then t.pending else (m, 0) :: t.pending
        by_cases hrm : r = m
        · subst hrm
          exact ⟨0, by simp [hr]⟩
        · obtain ⟨since, hmem⟩ := ih.complete r (by simp only [Tracker.tracked, hm, decide_eq_true_eq]; omega) hr
          refine ⟨since, ?_⟩
          split
          · exact hmem
          · exact List.mem_cons_of_mem _ hmem
      · intro p hp
        change p ∈ if Current src vec t.rows m then t.pending else (m, 0) :: t.pending at hp
        split at hp
        · exact ih.since p hp
        · rcases List.mem_cons.1 hp with rfl | hp
          · exact Or.inl rfl
          · exact ih.since p hp
    | finish m hm hlast =>
      refine ⟨ih.stamps, ih.matched, ?_, ih.since, ih.floor, ih.floor_le⟩
      intro r _ hr
      by_cases hrm : r < m
      · exact ih.complete r (by simpa [Tracker.tracked, hm] using hrm) hr
      · exact absurd (Or.inl (hlast r (Nat.le_of_not_lt hrm))) hr
    | rescan =>
      exact ⟨ih.stamps, ih.matched, by simp [Tracker.tracked], by simp, fun r hr => ih.report hr, ih.covered_le⟩

/-! ## What a report promises -/

/-- **Coverage is sound.** Suppose that in state `s` the tracker has followed the log up to its position `A`, an
applied watermark (a timestamp a read may be served at). Then in every later state, at every snapshot `T` at or
above `A`, an entity without its current vector was unsettled after what the tracker reported: its sources were
written, or its vector removed, above `C` and at or below `T`. -/
theorem coverage_sound {cfg : Config} {s : State} (hp : cfg.honourPast = false) (hw : cfg.readsWait = true)
    (h : Reach cfg s) {row : ℕ → Key} {src vec : Body} {t : Tracker} (ht : Tracks src vec t)
    (hrows : t.rows = upTo s.log t.pos) (hc : canRead cfg s t.pos = true) (as : List Action)
    (hwf : AllEmbed row src vec (run cfg s as).log) {T : Ts} (hT : t.pos ≤ T) {r : ℕ}
    (hr : ¬ Current src vec (upTo (run cfg s as).log T) r) :
    ∃ e ∈ (run cfg s as).log, t.covered < e.ts ∧ e.ts ≤ T ∧ Unsettles src vec e r := by
  have hinv := trackInv ht
  obtain ⟨rest, hrest, habove⟩ := feed_final hp hw hc as
  have hreach := reach_run h as
  have hord : (upTo (run cfg s as).log T).Pairwise (fun a b => a.ts < b.ts) :=
    ((log_ordered hp hreach).sublist (List.sublist_append_left _ _)).sublist List.filter_sublist
  -- the snapshot is what the tracker has followed, then entries above its position
  obtain ⟨Q, hQ, hQpos⟩ := upTo_split hord t.pos
  have hpre : upTo (upTo (run cfg s as).log T) t.pos = t.rows := by
    have hrest0 : upTo rest t.pos = [] := List.filter_eq_nil_iff.2 fun e he => by simpa using habove e he
    have h1 : upTo (upTo (run cfg s as).log T) t.pos = upTo (run cfg s as).log t.pos := by
      simp only [upTo, List.filter_filter]
      refine List.filter_congr fun e _ => ?_
      rw [Bool.eq_iff_iff]
      simp only [Bool.and_eq_true, decide_eq_true_eq]
      omega
    rw [h1, hrest, upTo, List.filter_append, ← upTo, ← upTo, hrest0, List.append_nil, hrows]
  rw [hpre] at hQ
  have hmatch : AllMatch src vec (upTo (run cfg s as).log T) := by
    obtain ⟨Q', hQ', -⟩ := upTo_split ((log_ordered hp hreach).sublist (List.sublist_append_left _ _)) T
    have := allMatch hreach hwf
    rw [hQ'] at this
    exact this.left
  have hmem : ∀ e ∈ upTo (run cfg s as).log T, e ∈ (run cfg s as).log ∧ e.ts ≤ T := fun e he => by
    simpa [upTo] using he
  rw [hQ] at hr hmatch hmem
  rcases noncurrent_append hmatch hr with hr | ⟨e, he, hu⟩
  · obtain ⟨e, he, hlt, hu⟩ := hinv.report hr
    obtain ⟨h1, h2⟩ := hmem e (List.mem_append_left _ he)
    exact ⟨e, h1, hlt, h2, hu⟩
  · obtain ⟨h1, h2⟩ := hmem e (List.mem_append_right _ he)
    exact ⟨e, h1, lt_of_le_of_lt hinv.covered_le (hQpos e he), h2, hu⟩

/-- **What is covered is current.** Waiting until the tracker reports `C`, then taking a snapshot at or above its
position, gives every entity left alone since `C` its current vector. -/
theorem covered_current {cfg : Config} {s : State} (hp : cfg.honourPast = false) (hw : cfg.readsWait = true)
    (h : Reach cfg s) {row : ℕ → Key} {src vec : Body} {t : Tracker} (ht : Tracks src vec t)
    (hrows : t.rows = upTo s.log t.pos) (hc : canRead cfg s t.pos = true) (as : List Action)
    (hwf : AllEmbed row src vec (run cfg s as).log) {T C : Ts} (hT : t.pos ≤ T) (hC : C ≤ t.covered) {r : ℕ}
    (hr : ∀ e ∈ (run cfg s as).log, C < e.ts → e.ts ≤ T → ¬ Unsettles src vec e r) :
    Current src vec (upTo (run cfg s as).log T) r := by
  by_contra hcon
  obtain ⟨e, he, h1, h2, h3⟩ := coverage_sound hp hw h ht hrows hc as hwf hT hcon
  exact hr e he (lt_of_le_of_lt hC h1) h2 h3

/-! ## Waiting does not help a snapshot already taken -/

namespace Late

def cfg0 : Config := { X := 10, W := 600 }

/-- Writes entity `0`'s sources, at key `0`. -/
def edit : Commit := ⟨0, 0, 0, 0, false, false, [], [0], [], none⟩

/-- The embedder's commit: entity `0`'s vector, at key `1`, guarding its row. -/
def embed : Commit := ⟨1, 1, 1, 1, false, false, [], [1], [.key 0], none⟩

def src : Body := fun e => if e.id = 0 then [(0, some [5])] else []

def vec : Body := fun e => if e.id = 1 then [(0, some [5])] else []

/-- The edit commits at `1`, and its vector at `2`. -/
def done : State := run cfg0 State.init [.prepare [edit], .publish, .prepare [embed], .publish]

theorem done_reach : Reach cfg0 done := reach_run .init _

theorem done_log : done.log = [edit.entry 1, embed.entry 2] := by decide

/-- The tracker that has followed both commits. -/
def tracker : Tracker := ⟨[edit.entry 1, embed.entry 2], 2, [], none, 0⟩

theorem tracks : Tracks src vec tracker := by
  have h0 : Tracks src vec ⟨[], 0, [], some 0, 0⟩ :=
    .start [] 0 (by simp) (fun P e Q h => by simp at h)
  have h1 : Tracks src vec ⟨[], 0, [], none, 0⟩ := h0.step (.finish _ 0 rfl fun _ _ => rfl)
  have h2 : Tracks src vec ⟨[edit.entry 1], 1, [(0, 1)], none, 0⟩ :=
    h1.step (.follow _ (edit.entry 1) (by decide) fun r d h => by simp [vec, edit, Commit.entry] at h)
  refine h2.step (.follow _ (embed.entry 2) (by decide) fun r d h => ?_)
  by_cases hr : r = 0
  · subst hr
    have hd : [5] = d := by simpa [vec, embed, Commit.entry] using h
    subst hd
    decide
  · have : (r == 0) = false := by simpa using hr
    simp [vec, embed, Commit.entry, List.lookup_cons, this] at h

/-- **A late vector is unseen.** The edit is at `1`, and the version is by now covered to `2`. A read at `1` still
finds the entity without its vector; a snapshot at `2` has it. -/
theorem late_vector_unseen :
    tracker.rows = done.log ∧ tracker.covered = 2 ∧ ¬ Current src vec (upTo done.log 1) 0 ∧
      Current src vec (upTo done.log 2) 0 := by
  decide

end Late

end Knowledge
