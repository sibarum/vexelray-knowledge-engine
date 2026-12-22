import KnowledgeProofs.Safety

/-!
# Knowledge engine: one batch

## What is proved

* `prepare_perm`: **determinism.** The outcome of a batch, the node's next state and every answer, depends
  only on the batch's commits, not on the order they arrived in, provided no two of them share a
  transaction id. The rank is a total order and the id its last tiebreak, so the sort takes any arrival
  order to the same sequence. (A commit's proposed timestamp is part of the commit; for an untrusted
  client it is the clock when the commit arrived, so it is fixed before the batch forms.)
* `resubmit`, `resubmit_alone`: **idempotency.** A commit whose idempotency key was decided within the
  window, added to any batch, leaves the node's next state exactly as it would have been without it,
  leaves every other commit's answer as it was, and is answered with the recorded outcome, every time it
  appears.
-/

namespace Knowledge

variable {cfg : Config} {s : State}

/-! ## 6. Determinism -/

instance : Std.Total Ranked := ⟨fun a b => le_total (rankKey a) (rankKey b)⟩

instance : IsTrans Commit Ranked := ⟨fun _ _ _ => le_trans (α := Bool ×ₗ ℕᵒᵈ ×ₗ ℕ ×ₗ Bool ×ₗ ℕ)⟩

/-- The transaction id is the rank's last component. -/
theorem id_eq_of_rankKey_eq {a b : Commit} (h : rankKey a = rankKey b) : a.id = b.id :=
  congrArg (fun k : Bool ×ₗ ℕᵒᵈ ×ₗ ℕ ×ₗ Bool ×ₗ ℕ =>
    (ofLex (ofLex (ofLex (ofLex k).2).2).2).2) h

/-- Two arrival orders of one batch with distinct ids sort to the same sequence. -/
theorem rankSort_perm {b₁ b₂ : List Commit} (hp : b₁.Perm b₂) (hn : (b₁.map Commit.id).Nodup) :
    rankSort b₁ = rankSort b₂ := by
  have h₁ := List.perm_insertionSort Ranked b₁
  have h₂ := List.perm_insertionSort Ranked b₂
  refine List.Perm.eq_of_pairwise (le := Ranked) ?_ (List.pairwise_insertionSort _ _)
    (List.pairwise_insertionSort _ _) (h₁.trans (hp.trans h₂.symm))
  intro x y hx hy hxy hyx
  have hx' : x ∈ b₁ := h₁.subset hx
  have hy' : y ∈ b₁ := hp.symm.subset (h₂.subset hy)
  exact List.inj_on_of_nodup_map hn hx' hy' (id_eq_of_rankKey_eq (le_antisymm hxy hyx))

/-- **Determinism.** A batch's outcome depends only on its set of commits, not on the order in which they
arrived. -/
theorem prepare_perm {b₁ b₂ : List Commit} (hp : b₁.Perm b₂) (hn : (b₁.map Commit.id).Nodup) :
    prepare cfg s b₁ = prepare cfg s b₂ := by
  simp only [prepare, decideBatch, rankSort_perm hp hn]

/-- A whole step, decide and publish, is as deterministic. -/
theorem step_perm {b₁ b₂ : List Commit} (hp : b₁.Perm b₂) (hn : (b₁.map Commit.id).Nodup) :
    step cfg s b₁ = step cfg s b₂ := by
  simp only [step, prepare_perm hp hn]

/-! ## 7. Idempotency -/

section Idem

variable {base : List Entry} {served : List Served} {now : Ts}

/-- Two working states that agree on everything but `c`'s answers. -/
def Agree (c : Commit) (a a' : Acc) : Prop :=
  a.clock = a'.clock ∧ a.seen = a'.seen ∧ a.accepted = a'.accepted ∧ a.claims = a'.claims ∧
    a.outcomes.filter (·.1 != c) = a'.outcomes.filter (·.1 != c)

theorem process_agree {c : Commit} {a a' : Acc} (h : Agree c a a') (x : Commit) :
    Agree c (process cfg base served now a x) (process cfg base served now a' x) := by
  obtain ⟨cl, se, ac, ou, cs⟩ := a
  obtain ⟨cl', se', ac', ou', cs'⟩ := a'
  obtain ⟨h1, h2, h3, h5, h4⟩ := h
  simp only at h1 h2 h3 h4 h5
  subst h1 h2 h3 h5
  cases hl : lookupSeen cfg se now x.idem with
  | some o => simp [process, hl, Agree, List.filter_append, h4]
  | none =>
    simp only [process, hl, judge]
    refine ⟨rfl, rfl, rfl, rfl, ?_⟩
    simp [record, List.filter_append, h4]

theorem foldl_agree {c : Commit} (l : List Commit) {a a' : Acc} (h : Agree c a a') :
    Agree c (l.foldl (process cfg base served now) a) (l.foldl (process cfg base served now) a') := by
  induction l generalizing a a' with
  | nil => exact h
  | cons x l ih => exact ih (process_agree h x)

/-- A key decided within the window stays decided, with the same outcome, through a batch. -/
theorem process_seen {c : Commit} {o : Outcome} {a : Acc} (h : lookupSeen cfg a.seen now c.idem = some o)
    (x : Commit) : lookupSeen cfg (process cfg base served now a x).seen now c.idem = some o := by
  unfold process
  split
  · exact h
  · next hx =>
    have hne : x.idem ≠ c.idem := by
      intro he
      rw [he, h] at hx
      exact absurd hx (by simp)
    simp only [record]
    rw [lookupSeen_cons_ne hne]
    exact h

end Idem

/-- **Idempotency.** Adding to a batch a commit whose key was decided within the window changes neither the
node's next state nor any other commit's answer, and the commit is answered with the recorded outcome. -/
theorem resubmit {c : Commit} {o : Outcome} (b : List Commit)
    (h : lookupSeen cfg s.seen s.clock c.idem = some o) :
    (prepare cfg s (c :: b)).1 = (prepare cfg s b).1 ∧
      (prepare cfg s (c :: b)).2.filter (·.1 != c) = (prepare cfg s b).2.filter (·.1 != c) ∧
      (c, o) ∈ (prepare cfg s (c :: b)).2 ∧
      ∀ o', (c, o') ∈ (prepare cfg s (c :: b)).2 → o' = o := by
  set f := process cfg (s.log ++ s.inflight) s.served s.clock
  set a₀ : Acc := ⟨s.clock, s.seen, [], [], s.claims⟩
  -- the sorted batch with `c` is the sorted batch without it, with `c` inserted somewhere
  obtain ⟨l₁, l₂, hsplit, hjoin⟩ : ∃ l₁ l₂, rankSort (c :: b) = l₁ ++ c :: l₂ ∧ rankSort b = l₁ ++ l₂ :=
    ⟨_, _, List.insertionSort_cons_eq_take_drop _ _ _, (List.takeWhile_append_dropWhile).symm⟩
  have hd : decideBatch cfg s (c :: b) = l₂.foldl f (f (l₁.foldl f a₀) c) := by
    simp [decideBatch, hsplit, f, a₀, List.foldl_append]
  have hd' : decideBatch cfg s b = l₂.foldl f (l₁.foldl f a₀) := by
    simp [decideBatch, hjoin, f, a₀, List.foldl_append]
  have hseen₁ : lookupSeen cfg (l₁.foldl f a₀).seen s.clock c.idem = some o :=
    foldl_inv f (fun a => lookupSeen cfg a.seen s.clock c.idem = some o) l₁ a₀
      (fun a x _ ha => process_seen ha x) h
  have hc : f (l₁.foldl f a₀) c = { l₁.foldl f a₀ with
      outcomes := (l₁.foldl f a₀).outcomes ++ [(c, o)] } := by
    simp only [f, process, hseen₁]
  have hagree : Agree c (decideBatch cfg s (c :: b)) (decideBatch cfg s b) := by
    rw [hd, hd']
    apply foldl_agree
    rw [hc]
    refine ⟨rfl, rfl, rfl, rfl, ?_⟩
    simp [List.filter_append]
  -- every answer to `c` is `o`
  have hall : ∀ o', (c, o') ∈ (decideBatch cfg s (c :: b)).outcomes → o' = o := by
    have := decideBatch_inv (cfg := cfg) (s := s) (fun a => lookupSeen cfg a.seen s.clock c.idem = some o ∧
        ∀ o', (c, o') ∈ a.outcomes → o' = o) (c :: b) ⟨h, by simp⟩
      (fun a x _ ⟨hs, ho⟩ => by
        refine ⟨process_seen hs x, fun o' ho' => ?_⟩
        by_cases hxc : x = c
        · subst hxc
          simp only [process, hs, List.mem_append, List.mem_singleton, Prod.mk.injEq, true_and] at ho'
          rcases ho' with ho' | rfl
          · exact ho o' ho'
          · rfl
        · obtain ⟨o'', ho''⟩ := process_outcomes (cfg := cfg) (base := s.log ++ s.inflight)
            (served := s.served) (now := s.clock) a x
          rw [ho''] at ho'
          simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq] at ho'
          rcases ho' with ho' | ⟨rfl, -⟩
          · exact ho o' ho'
          · exact absurd rfl hxc)
    exact this.2
  obtain ⟨o', ho'⟩ := prepare_answers (cfg := cfg) (s := s) (List.mem_cons_self (a := c) (l := b))
  have hoo : o' = o := hall o' ho'
  subst hoo
  obtain ⟨h1, h2, h3, h5, h4⟩ := hagree
  refine ⟨?_, h4, ho', hall⟩
  simp only [prepare, h1, h2, h3, h5]

/-- **Idempotency, alone.** Resubmitting a decided commit by itself changes nothing and returns the
original outcome. -/
theorem resubmit_alone {c : Commit} {o : Outcome} (h : lookupSeen cfg s.seen s.clock c.idem = some o) :
    prepare cfg s [c] = (s, [(c, o)]) := by
  simp [prepare, decideBatch, rankSort, process, h]

end Knowledge
