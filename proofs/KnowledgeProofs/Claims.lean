import KnowledgeProofs.Liveness
import KnowledgeProofs.Feed

/-!
# Knowledge engine: claims, and commits that outlive the deadline

Slice 6 (`docs/plans/slice-6-priority-and-embedders.md`, §6.1) lets a priority transaction stay open past the
deadline. It claims what it will write and holds what it relies on, and until it ends no other commit may write a
key those claims cover. Every theorem of `Safety`, `Batch`, `Feed` and `References` holds with claims in the model:
a claim only refuses commits, which adds nothing to the log.

## What is proved

* `claims_exclusive`: no two owners' claims cover a common key where either is a claim to write.
* `claimed_untouched`: while a claim stands, nothing accepted writes a key it covers. Its owner's own commit
  releases it, so that is nobody at all.
* `claimed_commit_wins`: a commit whose writes are all under its owner's write claims and whose guards are all
  under its claims, none of them changed since its snapshot when they were granted, commits. No deadline, rank
  or number of rivals enters into it.
* `claim_then_snapshot`, `claim_checked`: both ways of claiming meet that condition. Claims made as a transaction
  begins do if the snapshot is taken afterwards, at or above everything then accepted. Claims made later do because
  the grant checks them against the snapshot.
* `commit_releases`: a commit accepted leaves its owner no claim.
* `resent_priority_harmless`: a commit sent again after its idempotency key is forgotten does not commit twice, if
  it wrote anything: its own first commit conflicts with it.
* `deadline_still_bounds`: a commit whose owner holds no claim, priority or not, is refused at its deadline.
* `unheld_guard_loses`: without holds, a priority transaction loses to a delete of a row it references.
  `held_guard_wins` is the same history with the hold, 100 ticks past a deadline of 10.
-/

namespace Knowledge

variable {cfg : Config} {s : State}

/-! ## Items and claims -/

/-- `meets` is what it says: some key is covered by both. -/
theorem meets_iff (a b : ReadItem) : a.meets b = true ↔ ∃ k, a.covers k = true ∧ b.covers k = true := by
  cases a with
  | key k => simp [ReadItem.meets, ReadItem.covers]
  | range lo hi =>
    cases b with
    | key k => simp [ReadItem.meets, ReadItem.covers]
    | range lo' hi' =>
      simp only [ReadItem.meets, ReadItem.covers, decide_eq_true_eq, Bool.and_eq_true]
      constructor
      · intro h
        exact ⟨max lo lo', by omega, by omega⟩
      · rintro ⟨k, h1, h2⟩
        omega

/-- Two claims that share a key, one of them to write, clash if their owners differ. -/
theorem clash_of_covers {a b : Claim} (ho : a.owner ≠ b.owner) (hk : a.kind = .write ∨ b.kind = .write) {k : Key}
    (ha : a.item.covers k = true) (hb : b.item.covers k = true) : a.clash b = true := by
  simp only [Claim.clash, Bool.and_eq_true, Bool.or_eq_true, decide_eq_true_eq]
  exact ⟨⟨ho, hk⟩, (meets_iff _ _).2 ⟨k, ha, hb⟩⟩

theorem quiet_iff {vs : List Entry} {r : ReadItem} {S : Ts} :
    quiet vs r S = true ↔ ∀ e ∈ vs, ∀ k ∈ e.writes, r.covers k = true → e.ts ≤ S := by
  simp only [quiet, List.all_eq_true, Bool.or_eq_true, decide_eq_true_eq, Bool.not_eq_true', List.any_eq_false]
  constructor
  · intro h e he k hk hc
    rcases h e he with h | h
    · exact h
    · exact absurd hc (h k hk)
  · intro h e he
    by_cases hS : e.ts ≤ S
    · exact Or.inl hS
    · exact Or.inr fun k hk hc => hS (h e he k hk hc)

theorem not_claimed {cls : List Claim} {c : Commit} (h : claimed cls c = false) {cl : Claim} (hcl : cl ∈ cls)
    (ho : c.owner ≠ some cl.owner) : ∀ k ∈ c.writes, cl.item.covers k = false := by
  intro k hk
  by_contra hc
  have : claimed cls c = true := by
    simp only [claimed, List.any_eq_true, Bool.and_eq_true, decide_eq_true_eq]
    exact ⟨k, hk, cl, hcl, ho, by simpa using hc⟩
  simp [h] at this

theorem mem_dropOwner {cls : List Claim} {o : Option ℕ} {cl : Claim} :
    cl ∈ dropOwner cls o ↔ cl ∈ cls ∧ o ≠ some cl.owner := by
  simp [dropOwner]

theorem judge_unclaimed {base : List Entry} {served : List Served} {now : Ts} {a : Acc} {c : Commit} {ts : Ts}
    (h : judge cfg base served now a c = .committed ts) : claimed a.claims c = false := by
  unfold judge at h
  split_ifs at h with h1 h2 h3
  simpa using h2

/-! ## Claims are exclusive -/

/-- No two standing claims clash. -/
def ExclInv (s : State) : Prop := ∀ a ∈ s.claims, ∀ b ∈ s.claims, a.clash b = false

theorem clash_comm (a b : Claim) : a.clash b = b.clash a := by
  rw [Bool.eq_iff_iff]
  simp only [Claim.clash, Bool.and_eq_true, Bool.or_eq_true, decide_eq_true_eq, meets_iff]
  constructor <;> rintro ⟨⟨h1, h2⟩, k, h3, h4⟩ <;> exact ⟨⟨h1.symm, h2.symm⟩, k, h4, h3⟩

theorem clash_same {a b : Claim} (h : a.owner = b.owner) : a.clash b = false := by
  simp [Claim.clash, h]

theorem owner_of_claimsOf {o : ℕ} {wants : List (ReadItem × ClaimKind)} {cl : Claim}
    (h : cl ∈ claimsOf o wants) : cl.owner = o := by
  simp only [claimsOf, List.mem_map] at h
  obtain ⟨w, -, rfl⟩ := h
  rfl

theorem exclInv (h : Reach cfg s) : ExclInv s := by
  induction h with
  | init => simp [ExclInv, State.init]
  | step a _ ih =>
    rename_i s _
    cases a with
    | tick d => exact ih
    | read r T =>
      simp only [exec, serve]
      split
      · exact ih
      · exact ih
    | prepare b =>
      exact fun x hx y hy => ih x (decideBatch_claims_sub s b hx) y (decideBatch_claims_sub s b hy)
    | publish => exact ih
    | release o => exact fun x hx y hy => ih x (mem_dropOwner.1 hx).1 y (mem_dropOwner.1 hy).1
    | claim o S wants =>
      simp only [exec, grant, ExclInv]
      split
      · next hg =>
        simp only [grantable, Bool.and_eq_true, List.all_eq_true, Bool.not_eq_true'] at hg
        intro x hx y hy
        rcases List.mem_append.1 hx with hx | hx <;> rcases List.mem_append.1 hy with hy | hy
        · exact ih x hx y hy
        · rw [clash_comm]; exact hg.1 y hy x hx
        · exact hg.1 x hx y hy
        · exact clash_same (by rw [owner_of_claimsOf hx, owner_of_claimsOf hy])
      · exact ih

/-- **Claims are exclusive.** Two claims of different owners, one of them to write, cover no common key. -/
theorem claims_exclusive (h : Reach cfg s) {a b : Claim} (ha : a ∈ s.claims) (hb : b ∈ s.claims)
    (ho : a.owner ≠ b.owner) (hk : a.kind = .write ∨ b.kind = .write) (k : Key) :
    ¬ (a.item.covers k = true ∧ b.item.covers k = true) := fun ⟨h1, h2⟩ => by
  have := clash_of_covers ho hk h1 h2
  simp [exclInv h a ha b hb] at this

/-! ## What is claimed is not touched -/

/-- While a batch is decided, if a claim still stands, nothing the batch accepted writes a key it covers. -/
theorem decideBatch_untouched (b : List Commit) {cl : Claim} (hcl : cl ∈ (decideBatch cfg s b).claims) :
    ∀ e ∈ (decideBatch cfg s b).accepted, ∀ k ∈ e.writes, cl.item.covers k = false := by
  revert hcl
  apply decideBatch_inv (fun a => cl ∈ a.claims → ∀ e ∈ a.accepted, ∀ k ∈ e.writes, cl.item.covers k = false)
  · simp
  · intro a x _ ha
    unfold process
    split
    · exact ha
    · cases hj : judge cfg (s.log ++ s.inflight) s.served s.clock a x with
      | committed ts =>
        simp only [record]
        intro hcl e he
        obtain ⟨hcl, ho⟩ := mem_dropOwner.1 hcl
        rcases List.mem_append.1 he with he | he
        · exact ha hcl e he
        · simp only [List.mem_singleton] at he
          subst he
          exact not_claimed (judge_unclaimed hj) hcl ho
      | conflict => exact ha
      | expired => exact ha
      | claimed => exact ha

/-- One action: if a claim stands after it, nothing it accepted writes a key the claim covers. -/
theorem exec_untouched (a : Action) {cl : Claim} (hcl : cl ∈ (exec cfg a s).claims) :
    ∃ new, (exec cfg a s).log ++ (exec cfg a s).inflight = s.log ++ s.inflight ++ new ∧
      ∀ e ∈ new, ∀ k ∈ e.writes, cl.item.covers k = false := by
  cases a with
  | tick d => exact ⟨[], by simp [exec], by simp⟩
  | read r T =>
    simp only [exec, serve]
    split <;> exact ⟨[], by simp, by simp⟩
  | prepare b =>
    exact ⟨(decideBatch cfg s b).accepted, by simp [exec, prepare], decideBatch_untouched b hcl⟩
  | publish => exact ⟨[], by simp [exec, publish], by simp⟩
  | claim o S wants => exact ⟨[], by simp [exec, grant], by simp⟩
  | release o => exact ⟨[], by simp [exec, release], by simp⟩

/-- Claim `cl` stands in `s` and after each of the actions `as`. -/
def Held (cfg : Config) (cl : Claim) : State → List Action → Prop
  | s, [] => cl ∈ s.claims
  | s, a :: as => cl ∈ s.claims ∧ Held cfg cl (exec cfg a s) as

theorem Held.start {cl : Claim} {as : List Action} (h : Held cfg cl s as) : cl ∈ s.claims := by
  cases as with
  | nil => exact h
  | cons a as => exact h.1

theorem Held.finish {cl : Claim} {as : List Action} (h : Held cfg cl s as) : cl ∈ (run cfg s as).claims := by
  induction as generalizing s with
  | nil => exact h
  | cons a as ih => exact ih h.2

/-- **What is claimed is not touched.** Through any actions a claim stands through, nothing is accepted that
writes a key it covers. -/
theorem claimed_untouched {cl : Claim} {as : List Action} (h : Held cfg cl s as) :
    ∃ new, (run cfg s as).log ++ (run cfg s as).inflight = s.log ++ s.inflight ++ new ∧
      ∀ e ∈ new, ∀ k ∈ e.writes, cl.item.covers k = false := by
  induction as generalizing s with
  | nil => exact ⟨[], by simp [run], by simp⟩
  | cons a as ih =>
    obtain ⟨new1, hnew1, h1⟩ := exec_untouched a h.2.start
    obtain ⟨new2, hnew2, h2⟩ := ih h.2
    refine ⟨new1 ++ new2, ?_, ?_⟩
    · change (run cfg (exec cfg a s) as).log ++ (run cfg (exec cfg a s) as).inflight = _
      rw [hnew2, hnew1, List.append_assoc]
    · intro e he
      rcases List.mem_append.1 he with he | he
      · exact h1 e he
      · exact h2 e he

/-! ## A claimed commit wins -/

/-- Claim `cl` stands in `s`, and has stood since a state where nothing it covers had changed after `S`. -/
def Kept (cfg : Config) (cl : Claim) (S : Ts) (s : State) : Prop :=
  ∃ s₀ as, s = run cfg s₀ as ∧ Held cfg cl s₀ as ∧ quiet (s₀.log ++ s₀.inflight) cl.item S = true

theorem Kept.mem {cl : Claim} {S : Ts} (h : Kept cfg cl S s) : cl ∈ s.claims := by
  obtain ⟨s₀, as, rfl, hh, -⟩ := h
  exact hh.finish

/-- Nothing a kept claim covers has changed after `S`. -/
theorem Kept.quiet {cl : Claim} {S : Ts} (h : Kept cfg cl S s) :
    ∀ e ∈ s.log ++ s.inflight, ∀ k ∈ e.writes, cl.item.covers k = true → e.ts ≤ S := by
  obtain ⟨s₀, as, rfl, hh, hq⟩ := h
  obtain ⟨new, hnew, hun⟩ := claimed_untouched hh
  intro e he k hk hc
  rw [hnew] at he
  rcases List.mem_append.1 he with he | he
  · exact quiet_iff.1 hq e he k hk hc
  · simp [hun e he k hk] at hc

/-- **Claim, then snapshot.** Claims granted as a transaction begins are kept for any snapshot at or above every
timestamp accepted by then. -/
theorem claim_then_snapshot {o : ℕ} {wants : List (ReadItem × ClaimKind)}
    (hg : grantable s none (claimsOf o wants) = true) {S : Ts} (hS : ∀ e ∈ s.log ++ s.inflight, e.ts ≤ S) :
    ∀ cl ∈ claimsOf o wants, Kept cfg cl S (exec cfg (.claim o none wants) s) :=
  fun cl hcl => ⟨exec cfg (.claim o none wants) s, [], rfl, by simp [Held, exec, grant, hg, hcl],
    quiet_iff.2 fun e he _ _ _ => hS e he⟩

/-- Claims granted later, against the transaction's snapshot, are kept for it. -/
theorem claim_checked {o : ℕ} {wants : List (ReadItem × ClaimKind)} {S : Ts}
    (hg : grantable s (some S) (claimsOf o wants) = true) :
    ∀ cl ∈ claimsOf o wants, Kept cfg cl S (exec cfg (.claim o (some S) wants) s) := by
  intro cl hcl
  refine ⟨exec cfg (.claim o (some S) wants) s, [], rfl, by simp [Held, exec, grant, hg, hcl], ?_⟩
  simp only [grantable, Bool.and_eq_true, List.all_eq_true] at hg
  exact hg.2 cl hcl

/-- A kept claim stays kept through any action it stands after. -/
theorem Kept.exec {cl : Claim} {S : Ts} (h : Kept cfg cl S s) (a : Action)
    (ha : cl ∈ (Knowledge.exec cfg a s).claims) : Kept cfg cl S (Knowledge.exec cfg a s) := by
  obtain ⟨s₀, as, rfl, hh, hq⟩ := h
  refine ⟨s₀, as ++ [a], by simp [run], ?_, hq⟩
  clear hq
  induction as generalizing s₀ with
  | nil => exact ⟨hh, ha⟩
  | cons b as ih => exact ⟨hh.1, ih _ ha hh.2⟩

/-- Everything `c` writes is under its owner's claims to write, everything it guards is under its owner's claims,
and all of them have been kept since its snapshot. -/
structure Covered (cfg : Config) (s : State) (o : ℕ) (c : Commit) : Prop where
  owner : c.owner = some o
  writes : ∀ k ∈ c.writes, ∃ cl, Kept cfg cl c.snapshot s ∧ cl.owner = o ∧ cl.kind = .write ∧
    cl.item.covers k = true
  guards : ∀ g ∈ c.guards, ∀ k, g.covers k = true → ∃ cl, Kept cfg cl c.snapshot s ∧ cl.owner = o ∧
    cl.item.covers k = true
  /-- It holds a claim at all; a commit that writes something does by `writes`. -/
  some_claim : ∃ cl ∈ s.claims, cl.owner = o

/-- **A claimed commit wins.** A commit covered by its owner's claims commits, in any batch, whatever its rank and
however long ago its snapshot was. (The conditions on the batch: no other commit shares its idempotency key, and
its transaction sends no other commit.) -/
theorem claimed_commit_wins (h : Reach cfg s) {o : ℕ} {c : Commit} (hc : Covered cfg s o c) {b : List Commit}
    (hmem : c ∈ b) (huniq : ∀ x ∈ b, x.idem = c.idem → x = c) (hown : ∀ x ∈ b, x.owner = some o → x = c)
    (hseen : lookupSeen cfg s.seen s.clock c.idem = none) :
    ∃ ts, (c, .committed ts) ∈ (prepare cfg s b).2 ∧ ∀ o', (c, o') ∈ (prepare cfg s b).2 →
      ∃ ts, o' = .committed ts := by
  -- until `c` is decided its owner's claims stand; once it is, it is committed
  have key : ((lookupSeen cfg (decideBatch cfg s b).seen s.clock c.idem = none ∧
        ∀ cl ∈ s.claims, cl.owner = o → cl ∈ (decideBatch cfg s b).claims) ∨
        ∃ ts, lookupSeen cfg (decideBatch cfg s b).seen s.clock c.idem = some (.committed ts)) ∧
      (∀ o', (c, o') ∈ (decideBatch cfg s b).outcomes → ∃ ts, o' = .committed ts) ∧
      (decideBatch cfg s b).claims ⊆ s.claims ∧
      ∀ cl ∈ (decideBatch cfg s b).claims, ∀ e ∈ (decideBatch cfg s b).accepted, ∀ k ∈ e.writes,
        cl.item.covers k = false := by
    apply decideBatch_inv (fun a => ((lookupSeen cfg a.seen s.clock c.idem = none ∧
        ∀ cl ∈ s.claims, cl.owner = o → cl ∈ a.claims) ∨
        ∃ ts, lookupSeen cfg a.seen s.clock c.idem = some (.committed ts)) ∧
      (∀ o', (c, o') ∈ a.outcomes → ∃ ts, o' = .committed ts) ∧ a.claims ⊆ s.claims ∧
      ∀ cl ∈ a.claims, ∀ e ∈ a.accepted, ∀ k ∈ e.writes, cl.item.covers k = false)
    · exact ⟨Or.inl ⟨hseen, fun _ h _ => h⟩, by simp, fun _ h => h, by simp⟩
    · intro a x hx ⟨hst, hout, hsub, hun⟩
      by_cases hxc : x = c
      · subst hxc
        rcases hst with ⟨hnone, hstand⟩ | ⟨ts, hs⟩
        · -- `c` is decided now
          have hj : ∃ ts, judge cfg (s.log ++ s.inflight) s.served s.clock a x = .committed ts := by
            obtain ⟨cl₀, hcl₀, hcl₀o⟩ := hc.some_claim
            have hhold : holding a.claims x = true := by
              simp only [holding, List.any_eq_true, decide_eq_true_eq]
              exact ⟨cl₀, hstand cl₀ hcl₀ hcl₀o, by rw [hc.owner, hcl₀o]⟩
            have hncl : claimed a.claims x = false := by
              by_contra hcon
              simp only [Bool.not_eq_false, claimed, List.any_eq_true, Bool.and_eq_true,
                decide_eq_true_eq] at hcon
              obtain ⟨k, hk, cl', hcl', ho', hcov'⟩ := hcon
              obtain ⟨cl, hkept, hclo, hkind, hcov⟩ := hc.writes k hk
              refine claims_exclusive h hkept.mem (hsub hcl') ?_ (Or.inl hkind) k ⟨hcov, hcov'⟩
              intro heq
              exact ho' (by rw [hc.owner, ← heq, hclo])
            have hncf : conflicts (s.log ++ s.inflight ++ a.accepted) x = false := by
              -- a newer version on a key under a kept claim of `o` is impossible
              have hold : ∀ cl, Kept cfg cl x.snapshot s → cl.owner = o → ∀ e ∈ s.log ++ s.inflight ++ a.accepted,
                  x.snapshot < e.ts → ∀ k ∈ e.writes, cl.item.covers k = false := by
                intro cl hkept hclo e he hlt k hk
                rcases List.mem_append.1 he with he | he
                · by_contra hcov
                  exact absurd (hkept.quiet e he k hk (by simpa using hcov)) (Nat.not_le.2 hlt)
                · exact hun cl (hstand cl hkept.mem hclo) e he k hk
              simp only [conflicts, List.any_eq_false, Bool.and_eq_true, Bool.or_eq_true, decide_eq_true_eq,
                not_and, not_or]
              intro e he hlt
              constructor
              · intro hov
                simp only [overlaps, List.any_eq_true, decide_eq_true_eq] at hov
                obtain ⟨k, hk, hkx⟩ := hov
                obtain ⟨cl, hkept, hclo, -, hcov⟩ := hc.writes k hkx
                simp [hold cl hkept hclo e he hlt k hk] at hcov
              · intro hg
                simp only [guarded, List.any_eq_true] at hg
                obtain ⟨k, hk, g, hgm, hgk⟩ := hg
                obtain ⟨cl, hkept, hclo, hcov⟩ := hc.guards g hgm k hgk
                simp [hold cl hkept hclo e he hlt k hk] at hcov
            exact ⟨_, by simp only [judge, hhold, hncl, hncf, Bool.true_eq_false, and_false, Bool.false_eq_true,
              ↓reduceIte]; rfl⟩
          obtain ⟨ts, hj⟩ := hj
          simp only [process, hnone, hj, record]
          refine ⟨Or.inr ⟨ts, lookupSeen_cons_self⟩, ?_, fun cl hcl => hsub (mem_dropOwner.1 hcl).1, ?_⟩
          · intro o' ho'
            simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq, true_and] at ho'
            rcases ho' with ho' | rfl
            · exact hout o' ho'
            · exact ⟨ts, rfl⟩
          · intro cl hcl e he
            obtain ⟨hcl, ho⟩ := mem_dropOwner.1 hcl
            rcases List.mem_append.1 he with he | he
            · exact hun cl hcl e he
            · simp only [List.mem_singleton] at he
              subst he
              exact not_claimed (judge_unclaimed hj) hcl ho
        · -- it was decided already
          simp only [process, hs]
          refine ⟨Or.inr ⟨ts, rfl⟩, ?_, hsub, hun⟩
          intro o' ho'
          simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq, true_and] at ho'
          rcases ho' with ho' | rfl
          · exact hout o' ho'
          · exact ⟨ts, rfl⟩
      · -- another commit: it releases no claim of `o`, and writes nothing claimed
        have hidem : x.idem ≠ c.idem := fun he => hxc (huniq x hx he)
        have hxo : x.owner ≠ some o := fun he => hxc (hown x hx he)
        have hout' : ∀ o₁ o', (c, o') ∈ a.outcomes ++ [(x, o₁)] → ∃ ts, o' = .committed ts := by
          intro o₁ o' ho'
          simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq] at ho'
          rcases ho' with ho' | ⟨rfl, -⟩
          · exact hout o' ho'
          · exact absurd rfl hxc
        unfold process
        split
        · exact ⟨hst, hout' _, hsub, hun⟩
        · cases hj : judge cfg (s.log ++ s.inflight) s.served s.clock a x with
          | committed ts =>
            simp only [record]
            rw [lookupSeen_cons_ne hidem]
            refine ⟨?_, hout' _, fun cl hcl => hsub (mem_dropOwner.1 hcl).1, ?_⟩
            · rcases hst with ⟨hnone, hstand⟩ | hs
              · exact Or.inl ⟨hnone, fun cl hcl hclo =>
                  mem_dropOwner.2 ⟨hstand cl hcl hclo, by rw [hclo]; exact hxo⟩⟩
              · exact Or.inr hs
            · intro cl hcl e he
              obtain ⟨hcl, ho⟩ := mem_dropOwner.1 hcl
              rcases List.mem_append.1 he with he | he
              · exact hun cl hcl e he
              · simp only [List.mem_singleton] at he
                subst he
                exact not_claimed (judge_unclaimed hj) hcl ho
          | conflict | expired | claimed =>
            simp only [record]
            rw [lookupSeen_cons_ne hidem]
            exact ⟨hst, hout' _, hsub, hun⟩
  obtain ⟨o', ho'⟩ := prepare_answers (cfg := cfg) (s := s) hmem
  obtain ⟨ts, rfl⟩ := key.2.1 o' ho'
  exact ⟨ts, ho', key.2.1⟩

/-! ## After the commit -/

/-- What a first commit leaves behind: its entry, above the clock it was decided at, and no claim of its owner. -/
theorem first_commit (hp : cfg.honourPast = false) {b : List Commit} {c : Commit} {ts : Ts}
    (huniq : ∀ x ∈ b, x.idem = c.idem → x = c) (hseen : lookupSeen cfg s.seen s.clock c.idem = none)
    (h : (c, .committed ts) ∈ (prepare cfg s b).2) :
    c.entry ts ∈ (prepare cfg s b).1.inflight ∧ s.clock < ts ∧
      ∀ cl ∈ (prepare cfg s b).1.claims, c.owner ≠ some cl.owner := by
  let Done : Acc → Ts → Prop := fun a ts =>
    c.entry ts ∈ a.accepted ∧ s.clock < ts ∧ ∀ cl ∈ a.claims, c.owner ≠ some cl.owner
  have key : s.clock ≤ (decideBatch cfg s b).clock ∧
      (∀ ts, lookupSeen cfg (decideBatch cfg s b).seen s.clock c.idem = some (.committed ts) →
        Done (decideBatch cfg s b) ts) ∧
      ∀ ts, (c, .committed ts) ∈ (decideBatch cfg s b).outcomes → Done (decideBatch cfg s b) ts := by
    apply decideBatch_inv (fun a => s.clock ≤ a.clock ∧
      (∀ ts, lookupSeen cfg a.seen s.clock c.idem = some (.committed ts) → Done a ts) ∧
      ∀ ts, (c, .committed ts) ∈ a.outcomes → Done a ts)
    · exact ⟨le_refl _, by simp [hseen], by simp⟩
    · intro a x hx ⟨hcl, hs, ho⟩
      cases hl : lookupSeen cfg a.seen s.clock x.idem with
      | some o =>
        simp only [process, hl]
        refine ⟨hcl, hs, fun ts hts => ?_⟩
        simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq] at hts
        rcases hts with hts | ⟨rfl, rfl⟩
        · exact ho ts hts
        · exact hs ts hl
      | none =>
        simp only [process, hl]
        cases hj : judge cfg (s.log ++ s.inflight) s.served s.clock a x with
        | committed t =>
          have ht : a.clock < t := (judge_committed hj).1 ▸ assignTs_gt_clock hp _ _ _
          simp only [record]
          have hkeep : ∀ ts, Done a ts → c.entry ts ∈ a.accepted ++ [x.entry t] ∧ s.clock < ts ∧
              ∀ cl ∈ dropOwner a.claims x.owner, c.owner ≠ some cl.owner := fun ts ⟨h1, h2, h3⟩ =>
            ⟨List.mem_append_left _ h1, h2, fun cl hcl => h3 cl (mem_dropOwner.1 hcl).1⟩
          by_cases hxc : x = c
          · subst hxc
            have hnew : x.entry t ∈ a.accepted ++ [x.entry t] ∧ s.clock < t ∧
                ∀ cl ∈ dropOwner a.claims x.owner, x.owner ≠ some cl.owner :=
              ⟨by simp, lt_of_le_of_lt hcl ht, fun cl hcl => (mem_dropOwner.1 hcl).2⟩
            refine ⟨le_max_of_le_left hcl, fun ts hts => ?_, fun ts hts => ?_⟩
            · rw [lookupSeen_cons_self] at hts
              simp only [Option.some.injEq, Outcome.committed.injEq] at hts
              subst hts
              exact hnew
            · simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq, true_and,
                Outcome.committed.injEq] at hts
              rcases hts with hts | rfl
              · exact hkeep ts (ho ts hts)
              · exact hnew
          · refine ⟨le_max_of_le_left hcl, fun ts hts => ?_, fun ts hts => ?_⟩
            · rw [lookupSeen_cons_ne fun he => hxc (huniq x hx he)] at hts
              exact hkeep ts (hs ts hts)
            · simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq] at hts
              rcases hts with hts | ⟨rfl, -⟩
              · exact hkeep ts (ho ts hts)
              · exact absurd rfl hxc
        | conflict | expired | claimed =>
          simp only [record]
          refine ⟨hcl, fun ts hts => ?_, fun ts hts => ?_⟩
          · by_cases hxc : x.idem = c.idem
            · rw [← hxc, lookupSeen_cons_self] at hts
              simp at hts
            · rw [lookupSeen_cons_ne hxc] at hts
              exact hs ts hts
          · simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq, reduceCtorEq, and_false,
              or_false] at hts
            exact ho ts hts
  obtain ⟨h1, h2, h3⟩ := key.2.2 ts h
  exact ⟨by simp [prepare, h1], h2, h3⟩

/-- **A commit releases its claims.** Once a priority transaction's commit is accepted, it holds nothing. -/
theorem commit_releases (hp : cfg.honourPast = false) {b : List Commit} {c : Commit} {ts : Ts} {o : ℕ}
    (ho : c.owner = some o) (huniq : ∀ x ∈ b, x.idem = c.idem → x = c)
    (hseen : lookupSeen cfg s.seen s.clock c.idem = none) (h : (c, .committed ts) ∈ (prepare cfg s b).2) :
    ∀ cl ∈ (prepare cfg s b).1.claims, cl.owner ≠ o := fun cl hcl heq =>
  (first_commit hp huniq hseen h).2.2 cl hcl (by rw [ho, heq])

/-- **Resending a priority transaction is harmless.** A commit accepted once, that wrote something, and whose
snapshot was not above the clock when it was, never commits again, in any later state, even when its idempotency
key has been forgotten. No deadline is needed for that, and no claim. -/
theorem resent_priority_harmless (hp : cfg.honourPast = false) {b b' : List Commit} {c : Commit} {ts : Ts}
    (hw : c.writes ≠ []) (hsnap : c.snapshot ≤ s.clock)
    (huniq : ∀ x ∈ b, x.idem = c.idem → x = c) (hseen : lookupSeen cfg s.seen s.clock c.idem = none)
    (h : (c, .committed ts) ∈ (prepare cfg s b).2) (as : List Action)
    (huniq' : ∀ x ∈ b', x.idem = c.idem → x = c)
    (hseen' : lookupSeen cfg (run cfg (prepare cfg s b).1 as).seen (run cfg (prepare cfg s b).1 as).clock
      c.idem = none) :
    ∀ ts', (c, .committed ts') ∉ (prepare cfg (run cfg (prepare cfg s b).1 as) b').2 := by
  obtain ⟨he, hts, -⟩ := first_commit hp huniq hseen h
  obtain ⟨-, new, hnew, -⟩ := run_fresh (cfg := cfg) (s := (prepare cfg s b).1) hp as
  have hin : c.entry ts ∈ (run cfg (prepare cfg s b).1 as).log ++ (run cfg (prepare cfg s b).1 as).inflight := by
    rw [hnew]
    exact List.mem_append_left _ (List.mem_append_right _ he)
  have hconf : conflicts ((run cfg (prepare cfg s b).1 as).log ++ (run cfg (prepare cfg s b).1 as).inflight) c
      = true := by
    simp only [conflicts, List.any_eq_true, Bool.and_eq_true, Bool.or_eq_true, decide_eq_true_eq]
    refine ⟨_, hin, lt_of_le_of_lt hsnap hts, Or.inl ?_⟩
    obtain ⟨k, hk⟩ := List.exists_mem_of_ne_nil _ hw
    simp only [overlaps, List.any_eq_true, decide_eq_true_eq]
    exact ⟨k, hk, hk⟩
  intro ts' hcon
  rcases committed_wins huniq' hseen' hconf _ hcon with h | h | h <;> cases h

/-- **The deadline still bounds everyone else.** A commit whose owner holds no claim, because it is not a priority
transaction's or because that transaction has ended, is refused at its deadline. -/
theorem deadline_still_bounds {b : List Commit} {c : Commit} (hdl : c.snapshot + cfg.X ≤ s.clock)
    (hno : ∀ cl ∈ s.claims, c.owner ≠ some cl.owner) (huniq : ∀ x ∈ b, x.idem = c.idem → x = c)
    (hseen : lookupSeen cfg s.seen s.clock c.idem = none) :
    ∀ o, (c, o) ∈ (prepare cfg s b).2 → o = .expired := by
  have key : (lookupSeen cfg (decideBatch cfg s b).seen s.clock c.idem = none ∨
        lookupSeen cfg (decideBatch cfg s b).seen s.clock c.idem = some .expired) ∧
      (∀ o, (c, o) ∈ (decideBatch cfg s b).outcomes → o = .expired) ∧
      (decideBatch cfg s b).claims ⊆ s.claims := by
    apply decideBatch_inv (fun a => (lookupSeen cfg a.seen s.clock c.idem = none ∨
        lookupSeen cfg a.seen s.clock c.idem = some .expired) ∧
      (∀ o, (c, o) ∈ a.outcomes → o = .expired) ∧ a.claims ⊆ s.claims)
    · exact ⟨Or.inl hseen, by simp, fun _ h => h⟩
    · intro a x hx ⟨hs, ho, hsub⟩
      by_cases hxc : x = c
      · subst hxc
        have hj : judge cfg (s.log ++ s.inflight) s.served s.clock a x = .expired := by
          have : holding a.claims x = false := by
            simp only [holding, List.any_eq_false, decide_eq_true_eq]
            exact fun cl hcl => hno cl (hsub hcl)
          simp [judge, hdl, this]
        have hout : ∀ o, (x, o) ∈ a.outcomes ++ [(x, Outcome.expired)] → o = .expired := by
          intro o hm
          simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq, true_and] at hm
          rcases hm with hm | rfl
          · exact ho o hm
          · rfl
        rcases hs with hs | hs
        · simp only [process, hs, hj, record]
          exact ⟨Or.inr lookupSeen_cons_self, hout, hsub⟩
        · simp only [process, hs]
          exact ⟨Or.inr trivial, hout, hsub⟩
      · have hidem : x.idem ≠ c.idem := fun he => hxc (huniq x hx he)
        have hout : ∀ o₁ o, (c, o) ∈ a.outcomes ++ [(x, o₁)] → o = .expired := by
          intro o₁ o hm
          simp only [List.mem_append, List.mem_singleton, Prod.mk.injEq] at hm
          rcases hm with hm | ⟨rfl, -⟩
          · exact ho o hm
          · exact absurd rfl hxc
        unfold process
        split
        · exact ⟨hs, hout _, hsub⟩
        · refine ⟨by simp only [record]; rw [lookupSeen_cons_ne hidem]; exact hs, hout _, ?_⟩
          cases judge cfg (s.log ++ s.inflight) s.served s.clock a x with
          | committed ts => exact fun cl hcl => hsub (mem_dropOwner.1 hcl).1
          | conflict | expired | claimed => exact hsub
  exact key.2.1

/-! ## Without holds -/

namespace Unheld

def cfg0 : Config := { X := 10, W := 600 }

/-- Creates row `2`. -/
def create : Commit := ⟨0, 0, 0, 0, false, false, [], [2], [], none⟩

/-- Priority transaction `7`: writes row `4`, which references row `2`, so it guards it. -/
def long : Commit := ⟨1, 1, 1, 1, false, true, [], [4], [.key 2], some 7⟩

/-- Another client deletes row `2`. -/
def delete : Commit := ⟨2, 2, 100, 100, false, false, [], [2], [], none⟩

/-- Row `2` exists. -/
def before : State := run cfg0 State.init [.prepare [create], .publish]

/-- `7` claims `wants`, a hundred ticks pass, and the delete arrives. -/
def after (wants : List (ReadItem × ClaimKind)) : State :=
  run cfg0 before [.claim 7 none wants, .tick 100, .prepare [delete], .publish]

def rowOnly : List (ReadItem × ClaimKind) := [(.key 4, .write)]

def withHold : List (ReadItem × ClaimKind) := [(.key 4, .write), (.key 2, .hold)]

/-- **A guard that is not held loses.** Claiming only what it writes, the priority transaction is refused because
the row it references was deleted meanwhile. -/
theorem unheld_guard_loses :
    (prepare cfg0 (run cfg0 before [.claim 7 none rowOnly, .tick 100]) [delete]).2 = [(delete, .committed 102)] ∧
      (prepare cfg0 (after rowOnly) [long]).2 = [(long, .conflict)] := by
  decide

/-- **With the hold it wins.** The delete is refused, and the priority transaction commits long past the deadline. -/
theorem held_guard_wins :
    (prepare cfg0 (run cfg0 before [.claim 7 none withHold, .tick 100]) [delete]).2 = [(delete, .claimed)] ∧
      (prepare cfg0 (after withHold) [long]).2 = [(long, .committed 102)] ∧
      long.snapshot + cfg0.X < (after withHold).clock := by
  decide

end Unheld

end Knowledge
