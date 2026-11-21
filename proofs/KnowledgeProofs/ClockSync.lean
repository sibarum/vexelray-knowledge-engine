import Mathlib

/-!
# Knowledge engine: worst-case clock synchronisation

Architecture.md §6.2–§6.3. A client keeps its clock synchronised with its gateway from round trips. Nodes
bound their mutual offset by `max_offset` and refuse what lies beyond it. A trusted client's timestamps are
honoured inside `[now − X, now + max_offset]`, and a client aborts locally when it predicts that its commit
would arrive after `snapshot + X`.

This file is separate from the commit protocol in `KnowledgeProofs/Model.lean`. It supplies the bounds the
protocol takes as given: how far apart clocks can be. Time is real-valued. A clock is a function from real
time to readings whose rate stays within `[1 − ρ, 1 + ρ]`.

## What is proved

1. `server_at_receipt`, `cristian`: **the round-trip bound.** After one exchange (the client sends at its
   reading `c₀`, the server stamps `s`, the client receives at `c₁`, round trip `D = c₁ − c₀`), the server's
   clock at the moment of receipt lies in `[s, s + (1 + g)·D]` with `g = 2ρ/(1 − ρ)`. A client that
   estimates the server's clock as `s + D/2` plus its own elapsed time `e` is off by at most
   `D/2 + g·(D + e)`. Only causality is used (the server stamps between send and receipt), not symmetric
   delays. With `ρ = 0` the `D/2` is attained (`midpoint_can_miss`).
2. `deadline_safe`, `rejected_only_by_delay`: **conservative deadline prediction.** A client that sends
   only when its estimate, plus its error bound `E`, plus `(1 + ρ)·L` for a one-way delay of at most `L`
   real time, is below `snapshot + X`, is never refused for the deadline unless the delay exceeded `L`.
   `midpoint_can_miss` is a client that subtracts nothing for error: it sends, its delay is within `L`, and
   it is refused.
3. `honest_precedence`, `window_admits_advantage`, `clamped_advantage`: **unfairness of trusted
   timestamps.** A trusted client that stamps its honest estimate beats a server-stamped commit only if
   that commit arrived less than `E/(1 − ρ)` real time before it stamped: precedence within its clock
   error and no more. But the server's window `[now − X, now + max_offset]` accepts a stamp `X` in the past,
   so a trusted client that stamps low gains `X` of precedence, far beyond any synchronisation error. This is
   a counterexample to bounded unfairness as the design stands. Ranking by `max(stamp, now − δ)` instead of
   the stamp bounds the advantage by `δ`.
4. `hlc_bounded`, `hlc_lead`, `hlc_synchronised`: **the HLC leads physical time by at most
   `max_offset`.** A node that refuses observed timestamps above its physical clock plus `max_offset` never
   has its HLC more than `max_offset` above its physical clock. If every node's physical clock is within
   `ε ≤ max_offset` of an upper envelope `M`, and messages carry HLC values at most `M` at their arrival,
   then nothing is ever refused and every HLC stays at most `M`, so within `ε` of its own physical clock.
5. `precision_lower_bound`: **the Lundelius–Lynch lower bound.** If message delays are only known to lie in
   `[d − u, d]`, no algorithm synchronises `n` clocks to better than `u·(1 − 1/n)` in the worst case. The
   proof shifts processes in real time while keeping every process's local view unchanged.
-/

namespace Knowledge.ClockSync

/-! ## Clocks with bounded drift -/

/-- Clock `C` runs at a rate in `[1 − ρ, 1 + ρ]`. -/
structure Drift (ρ : ℝ) (C : ℝ → ℝ) : Prop where
  lower : ∀ ⦃t t' : ℝ⦄, t ≤ t' → (1 - ρ) * (t' - t) ≤ C t' - C t
  upper : ∀ ⦃t t' : ℝ⦄, t ≤ t' → C t' - C t ≤ (1 + ρ) * (t' - t)

/-- How much the drift inflates an interval measured on a drifting clock: `2ρ/(1 − ρ)`. -/
noncomputable def gain (ρ : ℝ) : ℝ := 2 * ρ / (1 - ρ)

variable {ρ : ℝ}

theorem gain_nonneg (h0 : 0 ≤ ρ) (h1 : ρ < 1) : 0 ≤ gain ρ :=
  div_nonneg (by linarith) (by linarith)

theorem gain_mul (h1 : ρ < 1) : gain ρ * (1 - ρ) = 2 * ρ := by
  unfold gain
  have : (1 - ρ) ≠ 0 := by linarith
  field_simp

/-- An interval of real time `x` that a drifting clock measured as at most `e` is, times `2ρ`, at most
`gain ρ · e`. -/
theorem two_rho_le (h0 : 0 ≤ ρ) (h1 : ρ < 1) {x e : ℝ} (hx : (1 - ρ) * x ≤ e) :
    2 * ρ * x ≤ gain ρ * e := by
  have := mul_le_mul_of_nonneg_left hx (gain_nonneg h0 h1)
  calc 2 * ρ * x = gain ρ * (1 - ρ) * x := by rw [gain_mul h1]
    _ = gain ρ * ((1 - ρ) * x) := by ring
    _ ≤ gain ρ * e := this

/-! ## 1. The round-trip bound -/

/-- One exchange, in real time: the client sends at `t₀`, the server stamps at `σ`, the client receives
at `t₁`. -/
structure Exchange where
  t₀ : ℝ
  σ : ℝ
  t₁ : ℝ

/-- The round trip as the client's clock measured it. -/
def rtt (C : ℝ → ℝ) (x : Exchange) : ℝ := C x.t₁ - C x.t₀

/-- The client's estimate of the server's clock when its own reads `c`: the stamp, half the round trip,
and the time elapsed on its clock since receipt. -/
noncomputable def estimate (C S : ℝ → ℝ) (x : Exchange) (c : ℝ) : ℝ :=
  S x.σ + rtt C x / 2 + (c - C x.t₁)

/-- The error bound for round trip `D` and elapsed client time `e`. -/
noncomputable def err (ρ D e : ℝ) : ℝ := D / 2 + gain ρ * (D + e)

section Exchange

variable {C S : ℝ → ℝ} {x : Exchange}

theorem rtt_nonneg (hC : Drift ρ C) (h1 : ρ < 1) (h01 : x.t₀ ≤ x.σ) (h12 : x.σ ≤ x.t₁) :
    0 ≤ rtt C x := by
  have := hC.lower (h01.trans h12)
  have : 0 ≤ (1 - ρ) * (x.t₁ - x.t₀) := mul_nonneg (by linarith) (by linarith)
  unfold rtt
  linarith

/-- **Where the server's clock is at receipt.** Between the stamp and the stamp plus `(1 + g)` times the
round trip. Causality alone gives this. -/
theorem server_at_receipt (hC : Drift ρ C) (hS : Drift ρ S) (h0 : 0 ≤ ρ) (h1 : ρ < 1)
    (h01 : x.t₀ ≤ x.σ) (h12 : x.σ ≤ x.t₁) :
    S x.σ ≤ S x.t₁ ∧ S x.t₁ ≤ S x.σ + (1 + gain ρ) * rtt C x := by
  have hl := hS.lower h12
  have hu := hS.upper h12
  have hT := hC.lower (h01.trans h12)
  have hpos : 0 ≤ (1 - ρ) * (x.t₁ - x.σ) := mul_nonneg (by linarith) (by linarith)
  have hmono : (1 + ρ) * (x.t₁ - x.σ) ≤ (1 + ρ) * (x.t₁ - x.t₀) :=
    mul_le_mul_of_nonneg_left (by linarith) (by linarith)
  have hsplit : (1 + ρ) * (x.t₁ - x.t₀) = (1 - ρ) * (x.t₁ - x.t₀) + 2 * ρ * (x.t₁ - x.t₀) := by ring
  have hg := two_rho_le h0 h1 hT
  refine ⟨by linarith, ?_⟩
  unfold rtt at hg ⊢
  nlinarith

/-- **Cristian's bound.** Estimating the server's clock from one exchange as the stamp plus half the
round trip plus the client's elapsed time is off by at most `D/2 + g·(D + e)`. -/
theorem cristian (hC : Drift ρ C) (hS : Drift ρ S) (h0 : 0 ≤ ρ) (h1 : ρ < 1)
    (h01 : x.t₀ ≤ x.σ) (h12 : x.σ ≤ x.t₁) {τ : ℝ} (hτ : x.t₁ ≤ τ) :
    |S τ - estimate C S x (C τ)| ≤ err ρ (rtt C x) (C τ - C x.t₁) := by
  obtain ⟨ha, hb⟩ := server_at_receipt hC hS h0 h1 h01 h12
  have hD := rtt_nonneg hC h1 h01 h12
  have hgD : 0 ≤ gain ρ * rtt C x := mul_nonneg (gain_nonneg h0 h1) hD
  have hSl := hS.lower hτ
  have hSu := hS.upper hτ
  have hCl := hC.lower hτ
  have hCu := hC.upper hτ
  have hd : (1 + ρ) * (τ - x.t₁) - (1 - ρ) * (τ - x.t₁) = 2 * ρ * (τ - x.t₁) := by ring
  have hg := two_rho_le h0 h1 hCl
  have hge : gain ρ * (rtt C x + (C τ - C x.t₁)) = gain ρ * rtt C x + gain ρ * (C τ - C x.t₁) := by ring
  have hgb : (1 + gain ρ) * rtt C x = rtt C x + gain ρ * rtt C x := by ring
  unfold estimate err
  rw [abs_le]
  constructor <;> linarith

end Exchange

/-! ## 2. Conservative deadline prediction -/

/-- **Deadline safety.** A client whose estimate `est` of the server's clock is within `E`, sending when
`est + E + (1 + ρ)·L < deadline`, reaches the server before the deadline whenever its one-way delay is at
most `L`. What it must subtract from its budget is `E + (1 + ρ)·L`. -/
theorem deadline_safe {S : ℝ → ℝ} (hS : Drift ρ S) (h0 : 0 ≤ ρ) {τ α est E L deadline : ℝ}
    (hest : |S τ - est| ≤ E) (hα : τ ≤ α) (hL : α - τ ≤ L)
    (hsend : est + E + (1 + ρ) * L < deadline) : S α < deadline := by
  have hu := hS.upper hα
  have hm : (1 + ρ) * (α - τ) ≤ (1 + ρ) * L := mul_le_mul_of_nonneg_left hL (by linarith)
  have := (abs_le.1 hest).2
  linarith

/-- **Refused only by delay.** If such a client is refused for the deadline, its delay exceeded `L`. -/
theorem rejected_only_by_delay {S : ℝ → ℝ} (hS : Drift ρ S) (h0 : 0 ≤ ρ) {τ α est E L deadline : ℝ}
    (hest : |S τ - est| ≤ E) (hα : τ ≤ α) (hsend : est + E + (1 + ρ) * L < deadline)
    (hrej : deadline ≤ S α) : L < α - τ := by
  by_contra h
  exact absurd (deadline_safe hS h0 hest hα (not_lt.1 h) hsend) (not_lt.2 hrej)

/-- With both clocks exact, the cheapest instance of everything above. -/
theorem drift_id : Drift 0 id := ⟨fun t t' _ => by simp, fun t t' _ => by simp⟩

/-- **Subtracting nothing for error misses deadlines.** Both clocks exact. The request takes no time and
the reply the whole round trip of `1`, so the server stamped `0` and the client's midpoint estimate is
`1/2` when the truth is `1`. A client that sends because `1/2 + L < 1` with `L = 1/10` arrives at server
time `1.1` and is refused, though its delay was exactly `L`. Cristian's bound for this exchange is `1/2`,
so the error is attained, and the safe rule does not send. -/
theorem midpoint_can_miss :
    let x : Exchange := ⟨0, 0, 1⟩
    let est := estimate id id x 1
    est + 1 / 10 < 1 ∧ (1 : ℝ) ≤ id (1 + 1 / 10) ∧ |id 1 - est| = err 0 (rtt id x) (1 - 1) ∧
      ¬ (est + err 0 (rtt id x) (1 - 1) + (1 + 0) * (1 / 10) < 1) := by
  simp only [estimate, err, rtt, gain, id]
  norm_num

/-! ## 3. Unfairness of trusted timestamps -/

/-- **An honest trusted stamp gains only its clock error.** A trusted client that stamps, at real time
`τ`, its estimate `est` (within `E` of the server's clock) ranks before a server-stamped commit that
arrived at real time `α ≤ τ` only if `(1 − ρ)·(τ − α) < E`. -/
theorem honest_precedence {S : ℝ → ℝ} (hS : Drift ρ S) {τ α est E : ℝ}
    (hest : |S τ - est| ≤ E) (hα : α ≤ τ) (hwin : est < S α) : (1 - ρ) * (τ - α) < E := by
  have := hS.lower hα
  have := (abs_le.1 hest).2
  linarith

/-- **The window grants more.** The server honours any stamp in `[now − X, now + max_offset]`; the stamp
`now − X` ranks ahead of a server stamp taken at that very moment by `X`, whatever the client's actual
synchronisation error `E < X`. -/
theorem window_admits_advantage {now X maxOffset E : ℝ} (hX : 0 ≤ X + maxOffset) (hE : E < X) :
    ∃ stamp, now - X ≤ stamp ∧ stamp ≤ now + maxOffset ∧ E < now - stamp :=
  ⟨now - X, le_rfl, by linarith, by linarith⟩

/-- **Clamping fixes it.** Ranking by `max(stamp, now − δ)` gives no stamp more than `δ` of precedence
over a server stamp taken at the moment of ranking. -/
theorem clamped_advantage (now δ stamp : ℝ) : now - max stamp (now - δ) ≤ δ := by
  have := le_max_right stamp (now - δ)
  linarith

/-! ## 4. The HLC's lead -/

/-- Something a node's HLC observes at real time `time`: a local event, or a message carrying `msg`. -/
structure Event where
  time : ℝ
  msg : Option ℝ

/-- The HLC's physical part after an event, on a node with physical clock `pt`: a message more than
`maxOffset` ahead of the physical clock is refused and changes nothing. -/
noncomputable def hlcStep (pt : ℝ → ℝ) (maxOffset : ℝ) (l : ℝ) (e : Event) : ℝ :=
  match e.msg with
  | none => max l (pt e.time)
  | some m => if m ≤ pt e.time + maxOffset then max l (max m (pt e.time)) else l

/-- The HLC after a sequence of events. -/
noncomputable def hlcRun (pt : ℝ → ℝ) (maxOffset : ℝ) (l : ℝ) (es : List Event) : ℝ :=
  es.foldl (hlcStep pt maxOffset) l

/-- **Any rising bound that covers the physical clock and every accepted message covers the HLC.** -/
theorem hlc_bounded (B pt : ℝ → ℝ) (maxOffset : ℝ) (hB : Monotone B) (hpt : ∀ t, pt t ≤ B t)
    {es : List Event} (hmsg : ∀ e ∈ es, ∀ m, e.msg = some m → m ≤ pt e.time + maxOffset → m ≤ B e.time)
    (hsort : es.Pairwise (fun a b => a.time ≤ b.time)) {t₀ l t : ℝ} (hl : l ≤ B t₀)
    (hstart : ∀ e ∈ es, t₀ ≤ e.time) (hend : t₀ ≤ t) (hes : ∀ e ∈ es, e.time ≤ t) :
    hlcRun pt maxOffset l es ≤ B t := by
  induction es generalizing l t₀ with
  | nil => exact hl.trans (hB hend)
  | cons e es ih =>
    have he := hstart e List.mem_cons_self
    have hstep : hlcStep pt maxOffset l e ≤ B e.time := by
      unfold hlcStep
      split
      · exact max_le (hl.trans (hB he)) (hpt _)
      · next m hm =>
        split
        · next hacc =>
          exact max_le (hl.trans (hB he)) (max_le (hmsg e List.mem_cons_self m hm hacc) (hpt _))
        · exact hl.trans (hB he)
    exact ih (fun e' he' => hmsg e' (List.mem_cons_of_mem _ he')) (List.pairwise_cons.1 hsort).2 hstep
      (fun e' he' => (List.pairwise_cons.1 hsort).1 e' he') (hes e List.mem_cons_self)
      (fun e' he' => hes e' (List.mem_cons_of_mem _ he'))

/-- **The HLC leads its physical clock by at most `max_offset`,** whatever it is sent, because it refuses
anything further ahead. -/
theorem hlc_lead (pt : ℝ → ℝ) (hpt : Monotone pt) {maxOffset : ℝ} (hm : 0 ≤ maxOffset)
    {es : List Event} (hsort : es.Pairwise (fun a b => a.time ≤ b.time)) {t₀ l t : ℝ}
    (hl : l ≤ pt t₀ + maxOffset) (hstart : ∀ e ∈ es, t₀ ≤ e.time) (hend : t₀ ≤ t)
    (hes : ∀ e ∈ es, e.time ≤ t) :
    hlcRun pt maxOffset l es ≤ pt t + maxOffset :=
  hlc_bounded (fun t => pt t + maxOffset) pt maxOffset (fun _ _ h => by simpa using hpt h)
    (fun t => by linarith) (fun _ _ _ _ h => h) hsort hl hstart hend hes

/-- **Synchronised clocks refuse nothing.** If the physical clock is within `ε ≤ max_offset` below a
rising envelope `M`, and every message is at most `M` when it arrives (as it is when the sender's HLC was at
most `M` when it sent), then no message is refused, and the HLC stays at most `M`, so within `ε` of the
node's own physical clock. -/
theorem hlc_synchronised (M pt : ℝ → ℝ) (hM : Monotone M) (hptM : ∀ t, pt t ≤ M t) {ε maxOffset : ℝ}
    (hMpt : ∀ t, M t ≤ pt t + ε) (hε : ε ≤ maxOffset) {es : List Event}
    (hmsg : ∀ e ∈ es, ∀ m, e.msg = some m → m ≤ M e.time)
    (hsort : es.Pairwise (fun a b => a.time ≤ b.time)) {t₀ l t : ℝ} (hl : l ≤ M t₀)
    (hstart : ∀ e ∈ es, t₀ ≤ e.time) (hend : t₀ ≤ t) (hes : ∀ e ∈ es, e.time ≤ t) :
    (∀ e ∈ es, ∀ m, e.msg = some m → m ≤ pt e.time + maxOffset) ∧
      hlcRun pt maxOffset l es ≤ pt t + ε := by
  refine ⟨fun e he m hm => (hmsg e he m hm).trans ((hMpt _).trans (by linarith)), ?_⟩
  exact (hlc_bounded M pt maxOffset hM hptM (fun e he m hm _ => hmsg e he m hm) hsort hl hstart hend
    hes).trans (hMpt t)

/-! ## 5. The Lundelius–Lynch lower bound -/

section LowerBound

variable {n : ℕ}

/-- A message from `src` to `dst`, sent at real time `send`, taking `delay`. -/
structure Msg (n : ℕ) where
  src : Fin n
  dst : Fin n
  send : ℝ
  delay : ℝ

/-- An execution: each process's hardware clock reads real time plus `offset i`, and the messages. -/
structure Exec (n : ℕ) where
  offset : Fin n → ℝ
  msgs : List (Msg n)

/-- What process `i` can observe: for each message, its local send time if it sent it and its local
receipt time if it received it. (It also learns how many messages there were, which only helps it.) -/
def view (E : Exec n) (i : Fin n) : List (Option ℝ × Option ℝ) :=
  E.msgs.map fun m =>
    (if m.src = i then some (m.send + E.offset i) else none,
     if m.dst = i then some (m.send + m.delay + E.offset i) else none)

/-- A synchronisation algorithm's result: each process adds an adjustment computed from its view. The
adjusted clock reads real time plus this. -/
def adjusted (f : Fin n → List (Option ℝ × Option ℝ) → ℝ) (E : Exec n) (i : Fin n) : ℝ :=
  E.offset i + f i (view E i)

/-- Every delay lies in `[d − u, d]`. -/
def Admissible (d u : ℝ) (E : Exec n) : Prop := ∀ m ∈ E.msgs, d - u ≤ m.delay ∧ m.delay ≤ d

/-- Run each process `i` earlier by `sh i` in real time, with its clock ahead by `sh i`: every local time
stays as it was, and delays absorb the difference. -/
def shift (sh : Fin n → ℝ) (E : Exec n) : Exec n where
  offset i := E.offset i + sh i
  msgs := E.msgs.map fun m => ⟨m.src, m.dst, m.send - sh m.src, m.delay + sh m.src - sh m.dst⟩

/-- No process can tell a shifted execution from the original. -/
theorem view_shift (sh : Fin n → ℝ) (E : Exec n) (i : Fin n) : view (shift sh E) i = view E i := by
  simp only [view, shift, List.map_map]
  apply List.map_congr_left
  intro m _
  simp only [Function.comp, Prod.mk.injEq]
  constructor
  · split_ifs with h
    · subst h; congr 1; ring
    · rfl
  · split_ifs with h
    · subst h; congr 1; ring
    · rfl

theorem adjusted_shift (f : Fin n → List (Option ℝ × Option ℝ) → ℝ) (sh : Fin n → ℝ) (E : Exec n)
    (i : Fin n) : adjusted f (shift sh E) i = adjusted f E i + sh i := by
  unfold adjusted
  rw [view_shift]
  simp only [shift]
  ring

/-- The adversary's delays: `d − u` from a lower-numbered process to a higher one, `d` otherwise. -/
def Adversarial (d u : ℝ) (E : Exec n) : Prop :=
  ∀ m ∈ E.msgs, m.delay = if m.src.val < m.dst.val then d - u else d

/-- Shift the first `k` processes by `u`. -/
def firstK (u : ℝ) (k : ℕ) (i : Fin n) : ℝ := if i.val < k then u else 0

theorem admissible_firstK {d u : ℝ} (hu : 0 ≤ u) {E : Exec n} (h : Adversarial d u E) (k : ℕ) :
    Admissible d u (shift (firstK u k) E) := by
  intro m' hm'
  simp only [shift, List.mem_map] at hm'
  obtain ⟨m, hm, rfl⟩ := hm'
  simp only [h m hm, firstK]
  split_ifs <;> constructor <;> linarith

/-- **No algorithm synchronises `n` clocks better than `u·(1 − 1/n)`.** Take any set of runs closed under
shifting processes in real time (a deterministic algorithm cannot tell the difference), containing a run
with the adversary's delays. If every admissible run ends with all adjusted clocks within `ε` of each
other, then `(n − 1)·u ≤ n·ε`. -/
theorem precision_lower_bound (hn : 0 < n) {d u ε : ℝ} (hu : 0 ≤ u) (Runs : Exec n → Prop)
    (hR : ∀ E sh, Runs E → Runs (shift sh E)) (f : Fin n → List (Option ℝ × Option ℝ) → ℝ)
    {E₀ : Exec n} (h₀ : Runs E₀) (hadv : Adversarial d u E₀)
    (hprec : ∀ E, Runs E → Admissible d u E → ∀ i j, |adjusted f E i - adjusted f E j| ≤ ε) :
    ((n : ℝ) - 1) * u ≤ n * ε := by
  -- in the run with the first `k + 1` processes shifted, process `k` is shifted and `k + 1` is not
  have step : ∀ k (hk : k + 1 < n),
      u - ε ≤ adjusted f E₀ ⟨k + 1, hk⟩ - adjusted f E₀ ⟨k, by omega⟩ := by
    intro k hk
    have := hprec _ (hR _ _ h₀) (admissible_firstK hu hadv (k + 1)) ⟨k, by omega⟩ ⟨k + 1, hk⟩
    rw [adjusted_shift, adjusted_shift, abs_le] at this
    simp only [firstK, show k < k + 1 from Nat.lt_succ_self k, lt_irrefl, ↓reduceIte] at this
    linarith
  have chain : ∀ j (hj : j < n), (j : ℝ) * (u - ε) ≤ adjusted f E₀ ⟨j, hj⟩ - adjusted f E₀ ⟨0, hn⟩ := by
    intro j
    induction j with
    | zero => intro _; simp
    | succ j ih =>
      intro hj
      have := ih (by omega)
      have := step j hj
      push_cast
      linarith
  have hlast := chain (n - 1) (by omega)
  have h0 : Admissible d u E₀ := by
    have := admissible_firstK hu hadv 0
    simpa [firstK, shift] using this
  have := (abs_le.1 (hprec E₀ h₀ h0 ⟨n - 1, by omega⟩ ⟨0, hn⟩)).2
  have hcast : ((n - 1 : ℕ) : ℝ) = (n : ℝ) - 1 := by
    rw [Nat.cast_sub (by omega)]; simp
  rw [hcast] at hlast
  nlinarith

/-- For two clocks: no better than half the delay uncertainty. -/
theorem precision_lower_bound_two {d u ε : ℝ} (hu : 0 ≤ u) (Runs : Exec 2 → Prop)
    (hR : ∀ E sh, Runs E → Runs (shift sh E)) (f : Fin 2 → List (Option ℝ × Option ℝ) → ℝ)
    {E₀ : Exec 2} (h₀ : Runs E₀) (hadv : Adversarial d u E₀)
    (hprec : ∀ E, Runs E → Admissible d u E → ∀ i j, |adjusted f E i - adjusted f E j| ≤ ε) :
    u / 2 ≤ ε := by
  have := precision_lower_bound (by norm_num) hu Runs hR f h₀ hadv hprec
  norm_num at this
  linarith

end LowerBound

end Knowledge.ClockSync
