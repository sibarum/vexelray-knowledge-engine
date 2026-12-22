import KnowledgeProofs.Batch

/-!
# Knowledge engine: a retrying client can starve

The deadline rule (architecture.md §6.3) says no write transaction starves, "none lives long enough to".
That bounds how long a transaction *lives*; it does not bound how many times a client may have to *retry*.
A retry takes a fresh snapshot, the newest there is, and "newer snapshot wins" then favours it over every
competitor that began earlier. It is not favoured over competitors that began later, and committed always
wins, so a client is still beaten every round by any competitor that begins after it and lands in the same
batch.

## What is proved

* `starvation`: an execution in which one client retries forever and loses every time. Each round its
  commit takes the newest snapshot, the clock itself, and a rival on the same key begins one tick later and
  arrives in the same batch. The rival ranks first (newer snapshot), commits, and the client's commit then
  conflicts with the rival's version. This happens for any deadline `X ≥ 2`, every round, forever.
* `alone_commits`: the converse when nobody competes. A commit alone in its batch, with a fresh key, within
  its deadline, with nothing it writes claimed by another transaction and nothing accepted after its snapshot
  on a key it writes, commits.

So the ranking guarantees progress for the system (some commit in a contended batch wins) but not for a
client. A client whose transactions take longer, from snapshot to arrival, than a competitor's can be
beaten every time. The design change it suggests is in the README.
-/

namespace Knowledge

variable {cfg : Config}

/-- One above every idempotency key the node has decided. -/
def freshIdem (s : State) : ℕ := s.seen.foldr (fun e m => max (e.idem + 1) m) 0

theorem lt_freshIdem {s : State} : ∀ e ∈ s.seen, e.idem < freshIdem s := by
  unfold freshIdem
  induction s.seen with
  | nil => simp
  | cons x l ih =>
    intro e he
    rcases List.mem_cons.1 he with rfl | he
    · exact lt_max_of_lt_left (Nat.lt_succ_self _)
    · exact lt_max_of_lt_right (ih e he)

theorem lookupSeen_none_of_lt {seen : List Seen} {now : Ts} {k : ℕ} (h : ∀ e ∈ seen, e.idem < k) :
    lookupSeen cfg seen now k = none := by
  simp only [lookupSeen, Option.map_eq_none_iff, List.find?_eq_none, Bool.and_eq_true, beq_iff_eq,
    decide_eq_true_eq, not_and]
  intro e he hk
  exact absurd hk (Nat.ne_of_lt (h e he))

/-- The client that keeps losing: a fresh snapshot (the clock itself) and a write to `k`. -/
def loser (s : State) (k : Key) : Commit :=
  ⟨0, freshIdem s, s.clock, s.clock, false, false, [.key k], [k], [], none⟩

/-- Its rival: begins one tick later, also writes `k`. -/
def rival (s : State) (k : Key) : Commit :=
  ⟨1, freshIdem s + 1, s.clock + 1, s.clock + 1, false, false, [], [k], [], none⟩

/-- One round: a tick, then both commits in one batch, decided and published. -/
def round (cfg : Config) (k : Key) (s : State) : State × List (Commit × Outcome) :=
  step cfg (exec cfg (.tick 1) s) [loser s k, rival s k]

/-- The state after `n` rounds. -/
def adversary (cfg : Config) (k : Key) : ℕ → State
  | 0 => State.init
  | n + 1 => (round cfg k (adversary cfg k n)).1

theorem reach_round {s : State} (h : Reach cfg s) (k : Key) : Reach cfg (round cfg k s).1 :=
  ((h.step (.tick 1)).step (.prepare _)).step .publish

theorem reach_adversary (k : Key) : ∀ n, Reach cfg (adversary cfg k n)
  | 0 => .init
  | n + 1 => reach_round (reach_adversary k n) k

theorem rival_first (s : State) (k : Key) : rankSort [loser s k, rival s k] = [rival s k, loser s k] := by
  have : ¬ Ranked (loser s k) (rival s k) := by
    simp only [Ranked, rankKey, loser, rival, Prod.Lex.toLex_le_toLex, Bool.not_false, lt_self_iff_false,
      false_or, true_and, OrderDual.toDual_lt_toDual, EmbeddingLike.apply_eq_iff_eq]
    omega
  simp [rankSort, List.insertionSort, List.orderedInsert, this]

theorem claimed_nil (c : Commit) : claimed [] c = false := by simp [claimed]

/-- Deciding a batch only ever drops claims. -/
theorem decideBatch_claims_sub (s : State) (b : List Commit) : (decideBatch cfg s b).claims ⊆ s.claims := by
  apply decideBatch_inv (fun a => a.claims ⊆ s.claims)
  · exact fun _ h => h
  · intro a x _ ha
    unfold process
    split
    · exact ha
    · cases judge cfg (s.log ++ s.inflight) s.served s.clock a x with
      | committed ts => exact fun _ h => ha (List.mem_filter.1 h).1
      | conflict => exact ha
      | expired => exact ha
      | claimed => exact ha

/-- Nobody claims anything in the adversary's execution. -/
theorem adversary_claims (k : Key) : ∀ n, (adversary cfg k n).claims = []
  | 0 => rfl
  | n + 1 => List.subset_nil.1 fun x hx => by
    have := decideBatch_claims_sub (cfg := cfg) (exec cfg (.tick 1) (adversary cfg k n)) _ hx
    rwa [show (exec cfg (.tick 1) (adversary cfg k n)).claims = [] from adversary_claims k n] at this

/-- In a round, the rival commits and the client's commit conflicts. -/
theorem round_outcomes (hX : 2 ≤ cfg.X) (hp : cfg.honourPast = false) {s : State} (h : Reach cfg s)
    (hcl : s.claims = []) (k : Key) : ∃ ts, (round cfg k s).2 = [(rival s k, .committed ts), (loser s k, .conflict)] := by
  set s₁ := exec cfg (.tick 1) s with hs₁
  have hle : ∀ e ∈ s₁.log ++ s₁.inflight, e.ts ≤ s.clock := ts_le_clock hp h
  have hfresh : ∀ e ∈ s₁.seen, e.idem < freshIdem s := lt_freshIdem
  set f := process cfg (s₁.log ++ s₁.inflight) s₁.served s₁.clock
  have hclock : s₁.clock = s.clock + 1 := rfl
  have hcl₁ : s₁.claims = [] := hcl
  -- the rival commits
  have hr : lookupSeen cfg s₁.seen s₁.clock (rival s k).idem = none :=
    lookupSeen_none_of_lt fun e he => Nat.lt_succ_of_lt (hfresh e he)
  have hrj : judge cfg (s₁.log ++ s₁.inflight) s₁.served s₁.clock ⟨s₁.clock, s₁.seen, [], [], s₁.claims⟩ (rival s k)
      = .committed (assignTs cfg s₁.served s₁.clock (rival s k)) := by
    have hnc : conflicts (s₁.log ++ s₁.inflight ++ []) (rival s k) = false := by
      simp only [conflicts, List.append_nil, List.any_eq_false, Bool.and_eq_true, decide_eq_true_eq,
        not_and]
      intro e he hlt
      have := hle e he
      simp only [rival] at hlt
      omega
    have hne : ¬ (rival s k).snapshot + cfg.X ≤ s₁.clock := by
      simp only [rival, hclock]
      omega
    simp only [judge, hne, false_and, ↓reduceIte, hcl₁, claimed_nil, hnc, Bool.false_eq_true]
  set ts := assignTs cfg s₁.served s₁.clock (rival s k)
  have hts : s.clock + 1 < ts := hclock ▸ assignTs_gt_clock hp _ _ _
  set a₁ := f ⟨s₁.clock, s₁.seen, [], [], s₁.claims⟩ (rival s k)
  have ha₁ : a₁ = record s₁.clock (rival s k) (.committed ts) ⟨s₁.clock, s₁.seen, [], [], s₁.claims⟩ := by
    simp only [a₁, f, process, hr, hrj, ts]
  -- the client conflicts with it
  have hl : lookupSeen cfg a₁.seen s₁.clock (loser s k).idem = none := by
    rw [ha₁]
    simp only [record]
    rw [lookupSeen_cons_ne (by simp [rival, loser])]
    exact lookupSeen_none_of_lt hfresh
  have hlj : judge cfg (s₁.log ++ s₁.inflight) s₁.served s₁.clock a₁ (loser s k) = .conflict := by
    have hc : conflicts (s₁.log ++ s₁.inflight ++ a₁.accepted) (loser s k) = true := by
      rw [ha₁]
      simp only [record, conflicts, List.any_eq_true, Bool.and_eq_true, decide_eq_true_eq]
      refine ⟨(rival s k).entry ts, by simp, ?_, ?_⟩
      · simp only [Commit.entry, loser]
        omega
      · simp [overlaps, Commit.entry, rival, loser]
    have hne : ¬ (loser s k).snapshot + cfg.X ≤ s₁.clock := by
      simp only [loser, hclock]
      omega
    have hac : a₁.claims = [] := by simp [ha₁, record, dropOwner, hcl₁]
    simp only [judge, hne, false_and, ↓reduceIte, hac, claimed_nil, hc, Bool.false_eq_true]
  refine ⟨ts, ?_⟩
  have : (round cfg k s).2 = (f a₁ (loser s k)).outcomes := by
    simp only [round, step, prepare, decideBatch, rival_first, List.foldl_cons, List.foldl_nil, f, a₁]
    rfl
  rw [this]
  change (process cfg (s₁.log ++ s₁.inflight) s₁.served s₁.clock a₁ (loser s k)).outcomes = _
  unfold process
  rw [hl]
  dsimp only
  rw [hlj, ha₁]
  rfl

/-- **Starvation.** For any deadline `X ≥ 2`, there is an execution in which a client retries forever,
each time with the freshest snapshot there is, and every one of its commits loses to a conflict. -/
theorem starvation (hX : 2 ≤ cfg.X) (hp : cfg.honourPast = false) (k : Key) (n : ℕ) :
    (loser (adversary cfg k n) k, .conflict) ∈ (round cfg k (adversary cfg k n)).2 ∧
      (loser (adversary cfg k n) k).snapshot = (adversary cfg k n).clock := by
  obtain ⟨ts, h⟩ := round_outcomes hX hp (reach_adversary k n) (adversary_claims k n) k
  exact ⟨by simp [h], rfl⟩

/-- **Progress without competition.** A commit alone in its batch, with a fresh key, within its deadline,
writing nothing another transaction has claimed and conflicting with nothing accepted, commits. -/
theorem alone_commits {s : State} {c : Commit}
    (hseen : lookupSeen cfg s.seen s.clock c.idem = none)
    (hdl : s.clock < c.snapshot + cfg.X)
    (hcl : claimed s.claims c = false)
    (hc : conflicts (s.log ++ s.inflight) c = false) :
    (prepare cfg s [c]).2 = [(c, .committed (assignTs cfg s.served s.clock c))] ∧
      (prepare cfg s [c]).1.inflight = s.inflight ++ [c.entry (assignTs cfg s.served s.clock c)] := by
  have hne : ¬ c.snapshot + cfg.X ≤ s.clock := Nat.not_le.2 hdl
  simp [prepare, decideBatch, rankSort, process, hseen, judge, hne, hcl, hc, record]

end Knowledge
