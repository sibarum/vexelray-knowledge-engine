import KnowledgeProofs.Safety

/-!
# Knowledge engine: changefeeds and a session's own writes

Slice 5 (`docs/plans/slice-5-server.md`, §6.7) gives clients two promises the commit protocol did not make
before. They are proved here, on the model of `KnowledgeProofs/Model.lean`, before they are built.

**A changefeed** subscribed from `T` gives the log's entries above `T` in log order. It first replays the log
as it is when the feed starts, then gives what each later log force appends (slice 5, C-8). Now and then it
sends a **watermark** `W`, a promise that nothing at or below `W` is still to come. The feed sends the applied
watermark, the highest timestamp a read could be served at now (`canRead`), so a watermark is a timestamp at
which a read may be served.

* `feed_ordered`, `feed_nodup`, `mem_feed`: a feed gives every entry of the log above `T`, each once, in
  timestamp order.
* `feed_seam`: replaying the log at the start, then giving what each later force appends, gives the same
  entries as the feed of the whole log at the end. Nothing is missed or repeated at the switch.
* `feed_final`: once a watermark `W` may be sent, every entry the log gains from then on is above `W`. So a
  consumer that has the feed up to the state where `W` was sent has every entry at or below `W` it will ever
  get.

**A session** remembers the timestamp of its latest commit and begins its next transaction at a snapshot at
or above it (slice 5, C-7).

* `read_your_writes`: a read served at a snapshot at or above a commit's timestamp sees that commit's versions
  on the keys it covers, in any state after the commit was accepted.

Each needs commit timestamps above the clock (`honourPast = false`), and the watermark and the read need reads
to wait for the batches in flight (`readsWait = true`), as `log_ordered` and `snapshot_consistent` do.

## Choices the model makes

* A feed's entries are whole log entries, so a commit's changes arrive together. A table filter keeps or drops
  whole entries by what they write, which does not change any argument here, so it is left out.
* The live part of a feed is what the log gains between two states, `t.log.drop s.log.length`. The Java feed
  is handed each force's records by the sequencer, which publishes them in that order.
-/

namespace Knowledge

variable {cfg : Config} {s : State}

/-! ## Fresh entries are above the clock -/

/-- What a batch accepts is above the clock it was decided at, and the batch's clock does not go back. -/
theorem decideBatch_fresh (hp : cfg.honourPast = false) (b : List Commit) :
    s.clock ≤ (decideBatch cfg s b).clock ∧ ∀ e ∈ (decideBatch cfg s b).accepted, s.clock < e.ts := by
  apply decideBatch_inv (fun a => s.clock ≤ a.clock ∧ ∀ e ∈ a.accepted, s.clock < e.ts)
  · exact ⟨le_refl _, by simp⟩
  · intro a x _ ⟨hcl, hacc⟩
    unfold process
    split
    · exact ⟨hcl, hacc⟩
    · cases hj : judge cfg (s.log ++ s.inflight) s.served s.clock a x with
      | committed ts =>
        have hts : a.clock < ts := (judge_committed hj).1 ▸ assignTs_gt_clock hp _ _ _
        simp only [record]
        refine ⟨le_max_of_le_left hcl, ?_⟩
        intro e he
        rcases List.mem_append.1 he with he | he
        · exact hacc e he
        · simp only [List.mem_singleton] at he
          subst he
          exact lt_of_le_of_lt hcl hts
      | conflict => exact ⟨hcl, hacc⟩
      | expired => exact ⟨hcl, hacc⟩
      | claimed => exact ⟨hcl, hacc⟩

/-- One action: the clock does not go back, and whatever it accepts is above the clock before it. -/
theorem exec_fresh (hp : cfg.honourPast = false) (a : Action) :
    s.clock ≤ (exec cfg a s).clock ∧ ∃ new,
      (exec cfg a s).log ++ (exec cfg a s).inflight = s.log ++ s.inflight ++ new ∧
      ∀ e ∈ new, s.clock < e.ts := by
  cases a with
  | tick d => exact ⟨Nat.le_add_right _ _, [], by simp [exec], by simp⟩
  | read r T =>
    simp only [exec, serve]
    split <;> exact ⟨le_refl _, [], by simp, by simp⟩
  | prepare b =>
    obtain ⟨hcl, hacc⟩ := decideBatch_fresh (s := s) hp b
    exact ⟨hcl, (decideBatch cfg s b).accepted, by simp [exec, prepare], hacc⟩
  | publish => exact ⟨le_refl _, [], by simp [exec, publish], by simp⟩
  | claim o S wants => exact ⟨le_refl _, [], by simp [exec, grant], by simp⟩
  | release o => exact ⟨le_refl _, [], by simp [exec, release], by simp⟩

/-- Any run: the clock does not go back, and whatever it accepts is above the clock it started at. -/
theorem run_fresh (hp : cfg.honourPast = false) (as : List Action) :
    s.clock ≤ (run cfg s as).clock ∧ ∃ new,
      (run cfg s as).log ++ (run cfg s as).inflight = s.log ++ s.inflight ++ new ∧
      ∀ e ∈ new, s.clock < e.ts := by
  induction as generalizing s with
  | nil => exact ⟨le_refl _, [], by simp [run], by simp⟩
  | cons a as ih =>
    obtain ⟨hcl1, new1, hnew1, hfresh1⟩ := exec_fresh (s := s) hp a
    obtain ⟨hcl2, new2, hnew2, hfresh2⟩ := ih (s := exec cfg a s)
    refine ⟨le_trans hcl1 hcl2, new1 ++ new2, ?_, ?_⟩
    · change (run cfg (exec cfg a s) as).log ++ (run cfg (exec cfg a s) as).inflight = _
      rw [hnew2, hnew1, List.append_assoc]
    · intro e he
      rcases List.mem_append.1 he with he | he
      · exact hfresh1 e he
      · exact lt_of_le_of_lt hcl1 (hfresh2 e he)

/-! ## The feed -/

/-- A changefeed subscribed from `T`, over a log: its entries above `T`, in log order. -/
def feed (log : List Entry) (T : Ts) : List Entry := log.filter (fun e => decide (T < e.ts))

/-- **A feed gives every entry above `T`, and nothing else.** -/
theorem mem_feed {log : List Entry} {T : Ts} {e : Entry} : e ∈ feed log T ↔ e ∈ log ∧ T < e.ts := by
  simp [feed]

/-- **A feed is in timestamp order.** -/
theorem feed_ordered (hp : cfg.honourPast = false) (h : Reach cfg s) (T : Ts) :
    (feed s.log T).Pairwise (fun a b => a.ts < b.ts) :=
  ((log_ordered hp h).sublist (List.sublist_append_left _ _)).sublist List.filter_sublist

/-- **A feed gives each entry once.** -/
theorem feed_nodup (hp : cfg.honourPast = false) (h : Reach cfg s) (T : Ts) : (feed s.log T).Nodup :=
  (feed_ordered hp h T).imp (fun hab heq => by subst heq; exact lt_irrefl _ hab)

/-- **The seam.** A feed started in state `s` replays `s`'s log, then gives what the log gains until `t`. That
is the feed of `t`'s whole log: nothing missed at the switch, nothing given twice. -/
theorem feed_seam (as : List Action) (T : Ts) :
    feed s.log T ++ feed ((run cfg s as).log.drop s.log.length) T = feed (run cfg s as).log T := by
  obtain ⟨rest, hrest⟩ := log_prefix_run (cfg := cfg) (s := s) as
  rw [← hrest, List.drop_left, feed, feed, feed, List.filter_append]

/-- **A watermark is final.** If a read at `W` could be served in state `s`, every entry the log gains from
`s` on is above `W`. A feed that has given `s`'s log and then sends `W` has given every entry at or below `W`
that any later state's log holds. -/
theorem feed_final (hp : cfg.honourPast = false) (hw : cfg.readsWait = true) {W : Ts}
    (hc : canRead cfg s W = true) (as : List Action) :
    ∃ rest, (run cfg s as).log = s.log ++ rest ∧ ∀ e ∈ rest, W < e.ts := by
  simp only [canRead, hw, Bool.not_true, Bool.false_or, Bool.and_eq_true, decide_eq_true_eq,
    List.all_eq_true] at hc
  obtain ⟨hWclock, hWinflight⟩ := hc
  obtain ⟨rest, hrest⟩ := log_prefix_run (cfg := cfg) (s := s) as
  obtain ⟨-, new, hnew, hfresh⟩ := run_fresh (cfg := cfg) (s := s) hp as
  refine ⟨rest, hrest.symm, ?_⟩
  have htail : rest ++ (run cfg s as).inflight = s.inflight ++ new := by
    rw [← hrest, List.append_assoc, List.append_assoc] at hnew
    exact List.append_cancel_left hnew
  intro e he
  have : e ∈ s.inflight ++ new := htail ▸ List.mem_append_left _ he
  rcases List.mem_append.1 this with hi | hn
  · exact hWinflight e hi
  · exact lt_of_le_of_lt hWclock (hfresh e hn)

/-- The feed of every later log, from a watermark: what a consumer gets after `W` is all above it. -/
theorem feed_after_watermark (hp : cfg.honourPast = false) (hw : cfg.readsWait = true) {W : Ts}
    (hc : canRead cfg s W = true) (as : List Action) (T : Ts) :
    ∀ e ∈ feed ((run cfg s as).log.drop s.log.length) T, W < e.ts := by
  obtain ⟨rest, hrest, habove⟩ := feed_final hp hw hc as
  intro e he
  rw [hrest, List.drop_left] at he
  exact habove e (mem_feed.1 he).1

/-! ## A session's own writes -/

/-- A read at `S` sees an entry's versions on the keys it covers, if the entry is in the log and not above `S`. -/
theorem mem_visible {log : List Entry} {e : Entry} (he : e ∈ log) {r : ReadItem} {S : Ts} (hS : e.ts ≤ S)
    {k : Key} (hk : k ∈ e.writes) (hr : r.covers k = true) : (k, e.ts) ∈ visible log r S := by
  simp only [visible, List.mem_flatMap]
  refine ⟨e, he, ?_⟩
  simp only [versions, hS, ↓reduceIte, List.mem_map, List.mem_filter]
  exact ⟨k, ⟨hk, hr⟩, rfl⟩

/-- **Read your writes.** A commit accepted in state `s`, appended or still waiting for its force, is seen, on
every key it writes that a read covers, by any read at a snapshot at or above its timestamp that is served in
any later state. A session that begins at or above its last commit's timestamp never misses that commit. -/
theorem read_your_writes (hw : cfg.readsWait = true) {e : Entry} (he : e ∈ s.log ++ s.inflight)
    (as : List Action) {S : Ts} (hS : e.ts ≤ S) (hc : canRead cfg (run cfg s as) S = true)
    {r : ReadItem} {k : Key} (hk : k ∈ e.writes) (hr : r.covers k = true) :
    (k, e.ts) ∈ visible (run cfg s as).log r S := by
  simp only [canRead, hw, Bool.not_true, Bool.false_or, Bool.and_eq_true, decide_eq_true_eq,
    List.all_eq_true] at hc
  obtain ⟨new, hnew⟩ : ∃ new, (run cfg s as).log ++ (run cfg s as).inflight = s.log ++ s.inflight ++ new := by
    induction as generalizing s with
    | nil => exact ⟨[], by simp [run]⟩
    | cons a as ih =>
      obtain ⟨new1, hnew1⟩ := accepted_extends (cfg := cfg) (s := s) a
      have he' : e ∈ (exec cfg a s).log ++ (exec cfg a s).inflight := by
        rw [hnew1]; exact List.mem_append_left _ he
      obtain ⟨new2, hnew2⟩ := ih he' hc
      exact ⟨new1 ++ new2, by
        change (run cfg (exec cfg a s) as).log ++ (run cfg (exec cfg a s) as).inflight = _
        rw [hnew2, hnew1, List.append_assoc]⟩
  have hin : e ∈ (run cfg s as).log ++ (run cfg s as).inflight := by
    rw [hnew]; exact List.mem_append_left _ he
  rcases List.mem_append.1 hin with hl | hi
  · exact mem_visible hl hS hk hr
  · exact absurd (hc.2 e hi) (Nat.not_lt.2 hS)

end Knowledge
