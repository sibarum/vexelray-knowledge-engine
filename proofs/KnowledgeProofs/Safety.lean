import KnowledgeProofs.Model

/-!
# Knowledge engine: what every execution keeps

Invariants of `Knowledge.Reach`, the states some execution of the node reaches: any interleaving of clock
ticks, reads, batch decisions and log forces.

## What is proved

* `log_ordered`: commit timestamps strictly increase along the log, and along the batches in flight after
  it. Changefeeds emit the log in order and watermarks promise that nothing lower is still to come; both
  rely on this. It needs every commit timestamp above the clock (`honourPast = false`).
* `snapshot_consistent`: a served read returned exactly the versions on the keys it covered with commit
  timestamp at most its own, as the log holds them now, in whatever later state. A transaction's reads are
  served reads at its snapshot, so this is snapshot consistency, and it is also repeatable reads.
* `read_stable`: once a read at `T` has been served, every commit appended later that writes a key the read
  covered (a key, or a key in a scanned range) has a timestamp above `T`.
  Both need reads to wait for the batches in flight (`readsWait = true`), each for those that write a key it
  covers (`canServe`); at or below the applied watermark none waits (`canServe_of_canRead`).
* `no_lost_update`: of two accepted commits whose write sets overlap, the later one's snapshot is at or
  above the earlier one's timestamp, so their lifetimes never overlap: first committer wins.
* `log_prefix`, `committed_wins`, `not_overtaken`: committed always wins. The log only grows. A commit that
  conflicts with a version already accepted loses, whatever its rank. And everything accepted later has a
  higher timestamp than everything accepted before.

`no_lost_update`, `log_prefix` and `committed_wins` hold under every configuration.
-/

namespace Knowledge

variable {cfg : Config} {s : State}

/-! ## Folds, caches and lookups -/

theorem foldl_inv {α β : Type*} (f : β → α → β) (P : β → Prop) (l : List α) (b : β)
    (h : ∀ b, ∀ x ∈ l, P b → P (f b x)) (hb : P b) : P (l.foldl f b) := by
  induction l generalizing b with
  | nil => exact hb
  | cons x l ih =>
    exact ih (f b x) (fun b y hy hb => h b y (List.mem_cons_of_mem _ hy) hb)
      (h b x List.mem_cons_self hb)

theorem cacheAt_cons (x : Served) (l : List Served) (k : Key) :
    cacheAt (x :: l) k = if x.item.covers k then max x.ts (cacheAt l k) else cacheAt l k := rfl

/-- The timestamp cache answers at least every read served on the key. -/
theorem cacheAt_ge {served : List Served} {sv : Served} {k : Key} (hsv : sv ∈ served)
    (hk : sv.item.covers k = true) : sv.ts ≤ cacheAt served k := by
  induction served with
  | nil => simp at hsv
  | cons x l ih =>
    rw [cacheAt_cons]
    rcases List.mem_cons.1 hsv with rfl | h
    · simp [hk]
    · have := ih h
      split
      · exact le_max_of_le_right this
      · exact this

theorem cacheFloor_gt {served : List Served} {ks : List Key} {k : Key} (hk : k ∈ ks) :
    cacheAt served k < cacheFloor served ks := by
  induction ks with
  | nil => simp at hk
  | cons x l ih =>
    change cacheAt served k < max (cacheAt served x + 1) (cacheFloor served l)
    rcases List.mem_cons.1 hk with rfl | h
    · exact lt_max_of_lt_left (Nat.lt_succ_self _)
    · exact lt_max_of_lt_right (ih h)

/-- A commit timestamp is above the cache of every key the commit writes. -/
theorem assignTs_gt_cache (served : List Served) (clock : Ts) {c : Commit} {k : Key} (hk : k ∈ c.writes) :
    cacheAt served k < assignTs cfg served clock c := by
  have := cacheFloor_gt (served := served) hk
  unfold assignTs
  split
  · exact lt_max_of_lt_left this
  · exact lt_max_of_lt_right (lt_max_of_lt_left this)

/-- Without `honourPast`, a commit timestamp is above the clock. -/
theorem assignTs_gt_clock (hp : cfg.honourPast = false) (served : List Served) (clock : Ts) (c : Commit) :
    clock < assignTs cfg served clock c := by
  simp only [assignTs, hp, Bool.false_and, Bool.false_eq_true, ↓reduceIte]
  exact lt_max_of_lt_left (Nat.lt_succ_self _)

theorem judge_committed {base : List Entry} {served : List Served} {now : Ts} {a : Acc} {c : Commit}
    {ts : Ts} (h : judge cfg base served now a c = .committed ts) :
    ts = assignTs cfg served a.clock c ∧ conflicts (base ++ a.accepted) c = false := by
  unfold judge at h
  split_ifs at h with h1 h2 h3
  simp only [Outcome.committed.injEq] at h
  exact ⟨h.symm, by simpa using h3⟩

theorem judge_of_conflicts {base : List Entry} {served : List Served} {now : Ts} {a : Acc} {c : Commit}
    (h : conflicts (base ++ a.accepted) c = true) :
    judge cfg base served now a c = .conflict ∨ judge cfg base served now a c = .expired ∨
      judge cfg base served now a c = .claimed := by
  unfold judge
  split_ifs <;> simp_all

theorem not_conflicts {vs : List Entry} {c : Commit} (h : conflicts vs c = false) {e : Entry} (he : e ∈ vs)
    (ho : overlaps e.writes c.writes = true) : e.ts ≤ c.snapshot := by
  simp only [conflicts, List.any_eq_false, Bool.and_eq_true, decide_eq_true_eq, not_and] at h
  exact Nat.le_of_not_lt fun hlt => h e he hlt (by simp [ho])

/-- A commit that does not conflict is at or above every version, after its snapshot, on a key it guards. -/
theorem not_conflicts_guarded {vs : List Entry} {c : Commit} (h : conflicts vs c = false) {e : Entry}
    (he : e ∈ vs) (hg : guarded c.guards e.writes = true) : e.ts ≤ c.snapshot := by
  simp only [conflicts, List.any_eq_false, Bool.and_eq_true, decide_eq_true_eq, not_and] at h
  exact Nat.le_of_not_lt fun hlt => h e he hlt (by simp [hg])

theorem conflicts_mono {vs vs' : List Entry} {c : Commit} (h : conflicts vs c = true) (hs : vs ⊆ vs') :
    conflicts vs' c = true := by
  simp only [conflicts, List.any_eq_true] at h ⊢
  obtain ⟨e, he, h⟩ := h
  exact ⟨e, hs he, h⟩

theorem lookupSeen_cons_ne {seen : List Seen} {e : Seen} {now : Ts} {k : ℕ} (h : e.idem ≠ k) :
    lookupSeen cfg (e :: seen) now k = lookupSeen cfg seen now k := by
  simp [lookupSeen, h]

theorem lookupSeen_cons_self {seen : List Seen} {now : Ts} {k : ℕ} {o : Outcome} :
    lookupSeen cfg (⟨k, now, o⟩ :: seen) now k = some o := by
  simp [lookupSeen]

/-! ## One commit at a time -/

section Process

variable {base : List Entry} {served : List Served} {now : Ts}

/-- Deciding a commit appends exactly one answer, for that commit. -/
theorem process_outcomes (a : Acc) (x : Commit) :
    ∃ o, (process cfg base served now a x).outcomes = a.outcomes ++ [(x, o)] := by
  unfold process
  split
  · exact ⟨_, rfl⟩
  · exact ⟨_, rfl⟩

/-- Deciding a commit only appends to what the batch has accepted. -/
theorem process_accepted (a : Acc) (x : Commit) :
    ∃ t, (process cfg base served now a x).accepted = a.accepted ++ t := by
  unfold process
  split
  · exact ⟨[], by simp⟩
  · cases judge cfg base served now a x with
    | committed ts => exact ⟨[x.entry ts], rfl⟩
    | conflict => exact ⟨[], by simp [record]⟩
    | expired => exact ⟨[], by simp [record]⟩
    | claimed => exact ⟨[], by simp [record]⟩

/-- Answers are only ever added. -/
theorem outcomes_prefix (l : List Commit) (a : Acc) :
    a.outcomes <+: (l.foldl (process cfg base served now) a).outcomes :=
  foldl_inv _ (fun a' => a.outcomes <+: a'.outcomes) l a
    (fun b x _ hb => by
      obtain ⟨o, ho⟩ := process_outcomes (cfg := cfg) (base := base) (served := served) (now := now) b x
      rw [ho]
      exact hb.trans (List.prefix_append _ _))
    (List.prefix_refl _)

/-- Every commit of a batch gets an answer. -/
theorem mem_outcomes {l : List Commit} {c : Commit} (hc : c ∈ l) (a : Acc) :
    ∃ o, (c, o) ∈ (l.foldl (process cfg base served now) a).outcomes := by
  induction l generalizing a with
  | nil => simp at hc
  | cons x l ih =>
    rw [List.foldl_cons]
    rcases List.mem_cons.1 hc with rfl | h
    · obtain ⟨o, ho⟩ := process_outcomes (cfg := cfg) (base := base) (served := served) (now := now) a c
      refine ⟨o, (outcomes_prefix l _).subset ?_⟩
      rw [ho]
      simp
    · exact ih h _

end Process

theorem decideBatch_inv (P : Acc → Prop) (b : List Commit)
    (h0 : P ⟨s.clock, s.seen, [], [], s.claims⟩)
    (h : ∀ a, ∀ x ∈ b, P a → P (process cfg (s.log ++ s.inflight) s.served s.clock a x)) :
    P (decideBatch cfg s b) :=
  foldl_inv _ P _ _ (fun a x hx => h a x ((List.perm_insertionSort _ _).subset hx)) h0

/-- Every commit of a batch gets an answer. -/
theorem prepare_answers {b : List Commit} {c : Commit} (hc : c ∈ b) :
    ∃ o, (c, o) ∈ (prepare cfg s b).2 :=
  mem_outcomes ((List.perm_insertionSort _ _).symm.subset hc) _

/-! ## Monotonicity -/

theorem served_mono {sv : Served} (a : Action) (h : sv ∈ s.served) : sv ∈ (exec cfg a s).served := by
  cases a with
  | tick d => exact h
  | read r T =>
    simp only [exec, serve]
    split
    · exact List.mem_cons_of_mem _ h
    · exact h
  | prepare b => exact h
  | publish => exact h
  | claim o S wants => exact h
  | release o => exact h

/-- The log only grows: nothing appended is ever undone. -/
theorem log_prefix (a : Action) : s.log <+: (exec cfg a s).log := by
  cases a with
  | tick d => exact List.prefix_refl _
  | read r T =>
    simp only [exec, serve]
    split <;> exact List.prefix_refl _
  | prepare b => exact List.prefix_refl _
  | publish => exact List.prefix_append _ _
  | claim o S wants => exact List.prefix_refl _
  | release o => exact List.prefix_refl _

/-- What has been accepted, appended or in flight, only grows at the end. -/
theorem accepted_extends (a : Action) :
    ∃ new, (exec cfg a s).log ++ (exec cfg a s).inflight = s.log ++ s.inflight ++ new := by
  cases a with
  | tick d => exact ⟨[], by simp [exec]⟩
  | read r T =>
    simp only [exec, serve]
    split <;> exact ⟨[], by simp⟩
  | prepare b => exact ⟨(decideBatch cfg s b).accepted, by simp [exec, prepare]⟩
  | publish => exact ⟨[], by simp [exec, publish]⟩
  | claim o S wants => exact ⟨[], by simp [exec, grant]⟩
  | release o => exact ⟨[], by simp [exec, release]⟩

theorem reach_run {s : State} (h : Reach cfg s) (as : List Action) : Reach cfg (run cfg s as) := by
  induction as generalizing s with
  | nil => exact h
  | cons a as ih => exact ih (h.step a)

theorem served_mono_run {sv : Served} (as : List Action) (h : sv ∈ s.served) :
    sv ∈ (run cfg s as).served := by
  induction as generalizing s with
  | nil => exact h
  | cons a as ih => exact ih (served_mono a h)

theorem log_prefix_run (as : List Action) : s.log <+: (run cfg s as).log := by
  induction as generalizing s with
  | nil => exact List.prefix_refl _
  | cons a as ih => exact (log_prefix a).trans ih

/-! ## 1. Log order is timestamp order -/

/-- Timestamps increase along the log and the batches in flight, and none is above the clock. -/
def OrderInv (s : State) : Prop :=
  (s.log ++ s.inflight).Pairwise (fun a b => a.ts < b.ts) ∧ ∀ e ∈ s.log ++ s.inflight, e.ts ≤ s.clock

theorem orderInv_prepare (hp : cfg.honourPast = false) (h : OrderInv s) (b : List Commit) :
    OrderInv (prepare cfg s b).1 := by
  have key : ((s.log ++ s.inflight) ++ (decideBatch cfg s b).accepted).Pairwise (fun a b => a.ts < b.ts) ∧
      ∀ e ∈ (s.log ++ s.inflight) ++ (decideBatch cfg s b).accepted, e.ts ≤ (decideBatch cfg s b).clock := by
    apply decideBatch_inv (fun a => ((s.log ++ s.inflight) ++ a.accepted).Pairwise (fun a b => a.ts < b.ts) ∧
      ∀ e ∈ (s.log ++ s.inflight) ++ a.accepted, e.ts ≤ a.clock)
    · simpa [OrderInv] using h
    · intro a x _ ⟨hpw, hle⟩
      unfold process
      split
      · exact ⟨hpw, hle⟩
      · cases hj : judge cfg (s.log ++ s.inflight) s.served s.clock a x with
        | committed ts =>
          have hts : a.clock < ts := (judge_committed hj).1 ▸ assignTs_gt_clock hp _ _ _
          simp only [record, ← List.append_assoc]
          refine ⟨List.pairwise_append.2 ⟨hpw, List.pairwise_singleton _ _, ?_⟩, ?_⟩
          · intro e he e' he'
            simp only [List.mem_singleton] at he'
            subst he'
            exact lt_of_le_of_lt (hle e he) hts
          · intro e he
            rcases List.mem_append.1 he with he | he
            · exact le_max_of_le_left (hle e he)
            · simp only [List.mem_singleton] at he
              subst he
              exact le_max_right _ _
        | conflict => exact ⟨hpw, hle⟩
        | expired => exact ⟨hpw, hle⟩
        | claimed => exact ⟨hpw, hle⟩
  simpa [prepare, OrderInv] using key

theorem orderInv_exec (hp : cfg.honourPast = false) (h : OrderInv s) (a : Action) :
    OrderInv (exec cfg a s) := by
  cases a with
  | tick d => exact ⟨h.1, fun e he => le_trans (h.2 e he) (Nat.le_add_right _ _)⟩
  | read r T =>
    simp only [exec, serve]
    split
    · exact h
    · exact h
  | prepare b => exact orderInv_prepare hp h b
  | publish => simpa [exec, publish, OrderInv] using h
  | claim o S wants => exact h
  | release o => exact h

theorem orderInv (hp : cfg.honourPast = false) (h : Reach cfg s) : OrderInv s := by
  induction h with
  | init => simp [OrderInv, State.init]
  | step a _ ih => exact orderInv_exec hp ih a

/-- **Log order is timestamp order.** Every entry of the log, and of the batches in flight after it, has
a lower commit timestamp than every entry after it. -/
theorem log_ordered (hp : cfg.honourPast = false) (h : Reach cfg s) :
    (s.log ++ s.inflight).Pairwise (fun a b => a.ts < b.ts) :=
  (orderInv hp h).1

/-- No commit timestamp is above the clock. -/
theorem ts_le_clock (hp : cfg.honourPast = false) (h : Reach cfg s) :
    ∀ e ∈ s.log ++ s.inflight, e.ts ≤ s.clock :=
  (orderInv hp h).2

/-! ## 2 and 4. Read stability and snapshot consistency -/

/-- A read sees nothing of entries whose versions on the keys it covers are all above it. -/
theorem visible_eq_nil {l : List Entry} {r : ReadItem} {T : Ts}
    (h : ∀ e ∈ l, ∀ k ∈ e.writes, r.covers k = true → T < e.ts) : visible l r T = [] := by
  simp only [visible, List.flatMap_eq_nil_iff]
  intro e he
  unfold versions
  split
  · next hle =>
    simp only [List.map_eq_nil_iff, List.filter_eq_nil_iff]
    intro k hk hc
    exact absurd (h e he k hk hc) (Nat.not_lt.2 hle)
  · rfl

/-- Conversely, a read that sees nothing of `l` is below every version in `l` on a key it covers. -/
theorem lt_of_visible_eq_nil {l : List Entry} {r : ReadItem} {T : Ts} (h : visible l r T = []) :
    ∀ e ∈ l, ∀ k ∈ e.writes, r.covers k = true → T < e.ts := by
  intro e he k hk hc
  simp only [visible, List.flatMap_eq_nil_iff] at h
  have := h e he
  unfold versions at this
  split at this
  · simp only [List.map_eq_nil_iff, List.filter_eq_nil_iff] at this
    exact absurd hc (this k hk)
  · next hle => exact Nat.lt_of_not_le hle

/-- What `canServe` says when reads wait. -/
theorem canServe_iff (hw : cfg.readsWait = true) {r : ReadItem} {T : Ts} :
    canServe cfg s r T = true ↔
      T ≤ s.clock ∧ ∀ e ∈ s.inflight, ∀ k ∈ e.writes, r.covers k = true → T < e.ts := by
  simp only [canServe, hw, Bool.not_true, Bool.false_or, Bool.and_eq_true, decide_eq_true_eq, List.all_eq_true,
    Bool.or_eq_true, Bool.not_eq_true', List.any_eq_false]
  refine and_congr_right fun _ => forall₂_congr fun e _ => ⟨fun h k hk hc => ?_, fun h => ?_⟩
  · rcases h with h | h
    · exact h
    · exact absurd hc (h k hk)
  · by_cases hT : T < e.ts
    · exact Or.inl hT
    · exact Or.inr fun k hk hc => hT (h k hk hc)

/-- At or below the applied watermark, a read of anything may be served. -/
theorem canServe_of_canRead {T : Ts} (h : canRead cfg s T = true) (r : ReadItem) : canServe cfg s r T = true := by
  simp only [canRead, canServe, Bool.and_eq_true, Bool.or_eq_true, List.all_eq_true] at h ⊢
  exact ⟨h.1, h.2.imp id fun h e he => Or.inl (h e he)⟩

/-- Every served read returned what the log now shows at its timestamp, and every batch in flight is above
it on the keys it covered. -/
def ReadInv (s : State) : Prop :=
  ∀ sv ∈ s.served, sv.result = visible s.log sv.item sv.ts ∧
    ∀ e ∈ s.inflight, ∀ k ∈ e.writes, sv.item.covers k = true → sv.ts < e.ts

theorem readInv_prepare (h : ReadInv s) (b : List Commit) : ReadInv (prepare cfg s b).1 := by
  have key : ∀ e ∈ (decideBatch cfg s b).accepted, ∀ sv ∈ s.served, ∀ k ∈ e.writes,
      sv.item.covers k = true → sv.ts < e.ts := by
    apply decideBatch_inv (fun a => ∀ e ∈ a.accepted, ∀ sv ∈ s.served, ∀ k ∈ e.writes,
      sv.item.covers k = true → sv.ts < e.ts)
    · simp
    · intro a x _ ha
      unfold process
      split
      · exact ha
      · cases hj : judge cfg (s.log ++ s.inflight) s.served s.clock a x with
        | committed ts =>
          intro e he sv hsv k hk hc
          simp only [record, List.mem_append, List.mem_singleton] at he
          rcases he with he | rfl
          · exact ha e he sv hsv k hk hc
          · rw [(judge_committed hj).1]
            exact lt_of_le_of_lt (cacheAt_ge hsv hc) (assignTs_gt_cache _ _ hk)
        | conflict => exact ha
        | expired => exact ha
        | claimed => exact ha
  intro sv hsv
  refine ⟨(h sv hsv).1, fun e he k hk hc => ?_⟩
  simp only [prepare, List.mem_append] at he
  rcases he with he | he
  · exact (h sv hsv).2 e he k hk hc
  · exact key e he sv hsv k hk hc

theorem readInv_exec (hw : cfg.readsWait = true) (h : ReadInv s) (a : Action) :
    ReadInv (exec cfg a s) := by
  cases a with
  | tick d => exact h
  | read r T =>
    simp only [exec, serve]
    split
    · next hc =>
      rw [canServe_iff hw] at hc
      intro sv hsv
      rcases List.mem_cons.1 hsv with rfl | hsv
      · exact ⟨rfl, hc.2⟩
      · exact h sv hsv
    · exact h
  | prepare b => exact readInv_prepare h b
  | publish =>
    intro sv hsv
    refine ⟨?_, by simp [exec, publish]⟩
    simp only [exec, publish, visible, List.flatMap_append]
    rw [← visible, ← visible, visible_eq_nil (h sv hsv).2, List.append_nil]
    exact (h sv hsv).1
  | claim o S wants => exact h
  | release o => exact h

theorem readInv (hw : cfg.readsWait = true) (h : Reach cfg s) : ReadInv s := by
  induction h with
  | init => simp [ReadInv, State.init]
  | step a _ ih => exact readInv_exec hw ih a

/-- **Snapshot consistency.** A served read returned exactly the versions, on the keys it covered, whose
commit timestamp is at most its own, as the log holds them now. -/
theorem snapshot_consistent (hw : cfg.readsWait = true) (h : Reach cfg s) {sv : Served}
    (hsv : sv ∈ s.served) : sv.result = visible s.log sv.item sv.ts :=
  (readInv hw h sv hsv).1

/-- **Repeatable reads.** What a served read sees never changes, in any later state. -/
theorem reads_repeatable (hw : cfg.readsWait = true) (h : Reach cfg s) {sv : Served}
    (hsv : sv ∈ s.served) (as : List Action) :
    visible (run cfg s as).log sv.item sv.ts = visible s.log sv.item sv.ts := by
  rw [← snapshot_consistent hw (reach_run h as) (served_mono_run as hsv), snapshot_consistent hw h hsv]

/-- **Read stability.** Once a read at `T` has been served, every commit appended afterwards that writes a
key the read covered has a timestamp above `T`. -/
theorem read_stable (hw : cfg.readsWait = true) (h : Reach cfg s) {sv : Served} (hsv : sv ∈ s.served)
    (as : List Action) :
    ∃ new, (run cfg s as).log = s.log ++ new ∧
      ∀ e ∈ new, ∀ k ∈ e.writes, sv.item.covers k = true → sv.ts < e.ts := by
  obtain ⟨new, hnew⟩ := log_prefix_run (cfg := cfg) (s := s) as
  refine ⟨new, hnew.symm, lt_of_visible_eq_nil ?_⟩
  have := reads_repeatable hw h hsv as
  rw [← hnew, visible, List.flatMap_append, ← visible, ← visible] at this
  simpa using this

/-! ## 3. No lost updates -/

/-- Of two accepted commits writing a common key, the later one's snapshot covers the earlier one. -/
def WriteInv (s : State) : Prop :=
  (s.log ++ s.inflight).Pairwise (fun a b => overlaps a.writes b.writes = true → a.ts ≤ b.snapshot)

theorem writeInv_prepare (h : WriteInv s) (b : List Commit) : WriteInv (prepare cfg s b).1 := by
  have key : ((s.log ++ s.inflight) ++ (decideBatch cfg s b).accepted).Pairwise
      (fun a b => overlaps a.writes b.writes = true → a.ts ≤ b.snapshot) := by
    apply decideBatch_inv (fun a => ((s.log ++ s.inflight) ++ a.accepted).Pairwise
      (fun a b => overlaps a.writes b.writes = true → a.ts ≤ b.snapshot))
    · simpa [WriteInv] using h
    · intro a x _ ha
      unfold process
      split
      · exact ha
      · cases hj : judge cfg (s.log ++ s.inflight) s.served s.clock a x with
        | committed ts =>
          have hc := (judge_committed hj).2
          simp only [record, ← List.append_assoc]
          refine List.pairwise_append.2 ⟨ha, List.pairwise_singleton _ _, ?_⟩
          intro e he e' he' ho
          simp only [List.mem_singleton] at he'
          subst he'
          exact not_conflicts hc he ho
        | conflict => exact ha
        | expired => exact ha
        | claimed => exact ha
  simpa [prepare, WriteInv] using key

theorem writeInv (h : Reach cfg s) : WriteInv s := by
  induction h with
  | init => simp [WriteInv, State.init]
  | step a _ ih =>
    rename_i s _
    cases a with
    | tick d => exact ih
    | read r T =>
      simp only [exec, serve]
      split
      · exact ih
      · exact ih
    | prepare b => exact writeInv_prepare ih b
    | publish => simpa [exec, publish, WriteInv] using ih
    | claim o S wants => exact ih
    | release o => exact ih

/-- **No lost updates (first committer wins).** No two accepted commits, appended or in flight, with
overlapping write sets have overlapping lifetimes: it is never the case that each one's snapshot is below
the other's commit timestamp. -/
theorem no_lost_update (h : Reach cfg s) :
    (s.log ++ s.inflight).Pairwise (fun a b => overlaps a.writes b.writes = true →
      ¬ (a.snapshot < b.ts ∧ b.snapshot < a.ts)) :=
  (writeInv h).imp fun hab ho ⟨_, h2⟩ => absurd (hab ho) (Nat.not_le.2 h2)

/-! ## 4. Guards -/

/-- Of two accepted commits, if the later one guards a key the earlier one writes, the later one's snapshot
covers the earlier one. -/
def GuardInv (s : State) : Prop :=
  (s.log ++ s.inflight).Pairwise (fun a b => guarded b.guards a.writes = true → a.ts ≤ b.snapshot)

theorem guardInv_prepare (h : GuardInv s) (b : List Commit) : GuardInv (prepare cfg s b).1 := by
  have key : ((s.log ++ s.inflight) ++ (decideBatch cfg s b).accepted).Pairwise
      (fun a b => guarded b.guards a.writes = true → a.ts ≤ b.snapshot) := by
    apply decideBatch_inv (fun a => ((s.log ++ s.inflight) ++ a.accepted).Pairwise
      (fun a b => guarded b.guards a.writes = true → a.ts ≤ b.snapshot))
    · simpa [GuardInv] using h
    · intro a x _ ha
      unfold process
      split
      · exact ha
      · cases hj : judge cfg (s.log ++ s.inflight) s.served s.clock a x with
        | committed ts =>
          have hc := (judge_committed hj).2
          simp only [record, ← List.append_assoc]
          refine List.pairwise_append.2 ⟨ha, List.pairwise_singleton _ _, ?_⟩
          intro e he e' he' hg
          simp only [List.mem_singleton] at he'
          subst he'
          exact not_conflicts_guarded hc he hg
        | conflict => exact ha
        | expired => exact ha
        | claimed => exact ha
  simpa [prepare, GuardInv] using key

theorem guardInv (h : Reach cfg s) : GuardInv s := by
  induction h with
  | init => simp [GuardInv, State.init]
  | step a _ ih =>
    rename_i s _
    cases a with
    | tick d => exact ih
    | read r T =>
      simp only [exec, serve]
      split
      · exact ih
      · exact ih
    | prepare b => exact guardInv_prepare ih b
    | publish => simpa [exec, publish, GuardInv] using ih
    | claim o S wants => exact ih
    | release o => exact ih

/-- **Guards hold (slice-2 §7.4).** Of two accepted commits, appended or in flight, where the later one
guards a key the earlier one writes, the earlier one committed at or below the later one's snapshot: nothing a
commit relied on without writing it changed between its snapshot and its commit. -/
theorem guards_hold (h : Reach cfg s) :
    (s.log ++ s.inflight).Pairwise (fun a b => guarded b.guards a.writes = true → a.ts ≤ b.snapshot) :=
  guardInv h

/-! ## 5. Committed always wins -/

/-- **Committed always wins.** A commit that conflicts with a version already accepted, appended or in
flight, loses, however high it ranks: every answer it gets is a conflict, a missed deadline or a claim. (The
condition on idempotency keys excludes the one exception: a commit sharing its key with another is
answered as that one.) -/
theorem committed_wins {b : List Commit} {c : Commit}
    (huniq : ∀ x ∈ b, x.idem = c.idem → x = c)
    (hseen : lookupSeen cfg s.seen s.clock c.idem = none)
    (hconf : conflicts (s.log ++ s.inflight) c = true) :
    ∀ o, (c, o) ∈ (prepare cfg s b).2 → o = .conflict ∨ o = .expired ∨ o = .claimed := by
  let Loses : Option Outcome → Prop := fun o => o = none ∨ o = some .conflict ∨ o = some .expired ∨
    o = some .claimed
  have key : Loses (lookupSeen cfg (decideBatch cfg s b).seen s.clock c.idem) ∧
      (∀ o, (c, o) ∈ (decideBatch cfg s b).outcomes → o = .conflict ∨ o = .expired ∨ o = .claimed) ∧
      conflicts (s.log ++ s.inflight ++ (decideBatch cfg s b).accepted) c = true := by
    apply decideBatch_inv (fun a => Loses (lookupSeen cfg a.seen s.clock c.idem) ∧
      (∀ o, (c, o) ∈ a.outcomes → o = .conflict ∨ o = .expired ∨ o = .claimed) ∧
      conflicts (s.log ++ s.inflight ++ a.accepted) c = true)
    · exact ⟨Or.inl hseen, by simp, by simpa using hconf⟩
    · intro a x hx ⟨hl, ho, hcf⟩
      have hcf' : conflicts (s.log ++ s.inflight ++
          (process cfg (s.log ++ s.inflight) s.served s.clock a x).accepted) c = true := by
        obtain ⟨t, ht⟩ := process_accepted (cfg := cfg) (base := s.log ++ s.inflight)
          (served := s.served) (now := s.clock) a x
        rw [ht]
        exact conflicts_mono hcf (by intro e; simp only [List.mem_append]; tauto)
      refine ⟨?_, ?_, hcf'⟩
      all_goals
        by_cases hxc : x = c
        · subst hxc
          unfold process
          split
          · next o hs =>
            first
            | simpa [hs] using hl
            | intro o' ho'
              simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq] at ho'
              rcases ho' with ho' | ⟨-, rfl⟩
              · exact ho o' ho'
              · rcases hl with h | h | h | h <;> simp_all
          · next hs =>
            have hj := judge_of_conflicts (cfg := cfg) (served := s.served) (now := s.clock) hcf
            first
            | simp only [record]
              rw [lookupSeen_cons_self]
              rcases hj with h | h | h <;> simp [Loses, h]
            | intro o' ho'
              simp only [record, List.mem_append, List.mem_singleton, Prod.mk.injEq] at ho'
              rcases ho' with ho' | ⟨-, rfl⟩
              · exact ho o' ho'
              · exact hj
        · have hidem : x.idem ≠ c.idem := fun he => hxc (huniq x hx he)
          unfold process
          split
          · first
            | exact hl
            | intro o' ho'
              simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq] at ho'
              rcases ho' with ho' | ⟨rfl, -⟩
              · exact ho o' ho'
              · exact absurd rfl hxc
          · first
            | simp only [record]
              rw [lookupSeen_cons_ne hidem]
              exact hl
            | intro o' ho'
              simp only [record, List.mem_append, List.mem_singleton, Prod.mk.injEq] at ho'
              rcases ho' with ho' | ⟨rfl, -⟩
              · exact ho o' ho'
              · exact absurd rfl hxc
  exact key.2.1

/-- **Never overtaken.** Whatever an action accepts comes after, and has a higher timestamp than, every
commit accepted before it. -/
theorem not_overtaken (hp : cfg.honourPast = false) (h : Reach cfg s) (a : Action) :
    ∃ new, (exec cfg a s).log ++ (exec cfg a s).inflight = s.log ++ s.inflight ++ new ∧
      ∀ e ∈ s.log ++ s.inflight, ∀ e' ∈ new, e.ts < e'.ts := by
  obtain ⟨new, hnew⟩ := accepted_extends (cfg := cfg) (s := s) a
  have := log_ordered hp (h.step a)
  rw [hnew, List.pairwise_append] at this
  exact ⟨new, hnew, this.2.2⟩

end Knowledge
