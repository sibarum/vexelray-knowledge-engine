import KnowledgeProofs.ClockSync

/-!
# Knowledge engine: a copy's promise expires under drift

architecture.md §11.1.1. A copy serves a read as current only up to the closed timestamp it holds, and past
that it waits, forwards or refuses. `KnowledgeProofs/Copies.lean` proves this safe assuming every copy's clock
stays within `maxOffset` of the owner's. This file, in `KnowledgeProofs/ClockSync.lean`'s real-valued model
of drifting clocks, shows where that assumption comes from and what it costs in real time.

A copy's reading of the time is its estimate of the owner's clock from its last exchange with the owner
(Cristian's estimate, `ClockSync.estimate`). Cristian's bound, `err ρ D e`, is computed from the copy's own
measurements: the round trip `D` and the time `e` its clock has counted since. A copy is **fresh** while that
bound is at most `maxOffset`, and serves a present-time read at real time `τ` only when it is fresh and its
reading is at or below the closed timestamp `K` it holds. Nothing in the check needs a message.

## What is proved

* `fresh_synced`: while fresh, the copy's reading is within `maxOffset` of the owner's clock. This is
  `Copies.lean`'s `Synced`, now a local check instead of an assumption.
* `stale_stays_stale`: freshness, once lost, stays lost until the next exchange: drift only grows the bound.
* `serves_owner_near`, `owner_below_serves`: **owner and copy agree on the expiry within `maxOffset`.** While
  the copy serves, the owner's clock is at most `K + maxOffset`; while the owner's clock is at most
  `K − maxOffset`, a fresh copy serves.
* `cut_off_stops`: **a cut-off copy stops by itself.** If the last closed timestamp it received was set at
  real time `t_c` with lead `λ`, it serves no present-time read after `t_c + (λ + maxOffset)/(1 − ρ)`.
* `acked_reading`: **commit wait holds in real time.** A commit acknowledged once the owner's clock is
  `maxOffset` past its timestamp is at or below every fresh copy's reading from then on, so a present-time
  read sees it (`Copies.read_sees`).
* `serves_if_lead_covers`: **what the lead must cover.** A fresh copy serves a present-time read at once if
  `maxOffset + (1 + ρ)·age ≤ λ`, where `age` is how long ago in real time the owner closed: the lead pays for
  the offset and for propagation, inflated by drift.
* `unchecked_misses`: without the freshness check, a drifting copy's present-time read misses an acknowledged
  commit.

## Not covered

* One exchange per copy; a later exchange starts a new estimate, and the results apply to each.
* The step from these real-time facts to `Copies.lean`'s discrete executions is by reading, not by a proof:
  `Copies.lean` takes `maxOffset` as given, and `fresh_synced` is what gives it.
-/

namespace Knowledge.Expiry

open Knowledge.ClockSync

/-- The copy's reading of the time at real time `τ`: its estimate of the owner's clock `O` from exchange
`x`, made with its own clock `C`. -/
noncomputable def reading (C O : ℝ → ℝ) (x : Exchange) (τ : ℝ) : ℝ := estimate C O x (C τ)

/-- The copy is fresh at `τ`: Cristian's bound, from its own round trip and elapsed time, is at most `m`. -/
def Fresh (ρ m : ℝ) (C : ℝ → ℝ) (x : Exchange) (τ : ℝ) : Prop := err ρ (rtt C x) (C τ - C x.t₁) ≤ m

/-- The copy serves a present-time read at `τ` holding closed timestamp `K`: it is fresh, and its reading is
at or below `K`. -/
def Serves (ρ m : ℝ) (C O : ℝ → ℝ) (x : Exchange) (K τ : ℝ) : Prop := Fresh ρ m C x τ ∧ reading C O x τ ≤ K

variable {ρ m : ℝ} {C O : ℝ → ℝ} {x : Exchange}

section
variable (hC : Drift ρ C) (hO : Drift ρ O) (h0 : 0 ≤ ρ) (h1 : ρ < 1) (h01 : x.t₀ ≤ x.σ) (h12 : x.σ ≤ x.t₁)
include hC hO h0 h1 h01 h12

/-- **Fresh means synchronised.** While fresh, the copy's reading is within `m` of the owner's clock. -/
theorem fresh_synced {τ : ℝ} (hτ : x.t₁ ≤ τ) (hf : Fresh ρ m C x τ) : |O τ - reading C O x τ| ≤ m :=
  (cristian hC hO h0 h1 h01 h12 hτ).trans hf

omit hO h01 h12 in
/-- **Stale stays stale.** Without a new exchange, a copy that is not fresh at `τ` is not fresh later. -/
theorem stale_stays_stale {τ τ' : ℝ} (hττ' : τ ≤ τ') (hs : ¬ Fresh ρ m C x τ) : ¬ Fresh ρ m C x τ' := by
  intro hf
  apply hs
  have hmono : C τ ≤ C τ' := by
    have := hC.lower hττ'
    have : 0 ≤ (1 - ρ) * (τ' - τ) := mul_nonneg (by linarith) (by linarith)
    linarith
  have hg := gain_nonneg h0 h1
  unfold Fresh err at hf ⊢
  have : gain ρ * (rtt C x + (C τ - C x.t₁)) ≤ gain ρ * (rtt C x + (C τ' - C x.t₁)) :=
    mul_le_mul_of_nonneg_left (by linarith) hg
  linarith

/-- **While the copy serves, the owner is at most `m` past the closed timestamp.** -/
theorem serves_owner_near {K τ : ℝ} (hτ : x.t₁ ≤ τ) (hs : Serves ρ m C O x K τ) : O τ ≤ K + m := by
  have := (abs_le.1 (fresh_synced hC hO h0 h1 h01 h12 hτ hs.1)).2
  linarith [hs.2]

/-- **While the owner is `m` short of the closed timestamp, a fresh copy serves.** -/
theorem owner_below_serves {K τ : ℝ} (hτ : x.t₁ ≤ τ) (hf : Fresh ρ m C x τ) (hK : O τ + m ≤ K) :
    Serves ρ m C O x K τ := by
  have := (abs_le.1 (fresh_synced hC hO h0 h1 h01 h12 hτ hf)).1
  exact ⟨hf, by linarith⟩

/-- **A cut-off copy stops by itself.** If the closed timestamp it holds was set at real time `t_c` with lead
`λ` (`K ≤ O t_c + λ`), the copy serves no present-time read later than `(λ + m)/(1 − ρ)` after `t_c`. -/
theorem cut_off_stops {K lead tc τ : ℝ} (hτ : x.t₁ ≤ τ) (htc : tc ≤ τ) (hK : K ≤ O tc + lead)
    (hs : Serves ρ m C O x K τ) : (1 - ρ) * (τ - tc) ≤ lead + m := by
  have := serves_owner_near hC hO h0 h1 h01 h12 hτ hs
  have := hO.lower htc
  linarith

/-- **Commit wait holds in real time.** A commit at `ts`, acknowledged at real time `ta` once the owner's clock
is `m` past `ts`, is at or below a fresh copy's reading at every later real time. -/
theorem acked_reading {ts ta τ : ℝ} (hτ : x.t₁ ≤ τ) (hta : ta ≤ τ) (hack : ts + m ≤ O ta)
    (hf : Fresh ρ m C x τ) : ts ≤ reading C O x τ := by
  have := (abs_le.1 (fresh_synced hC hO h0 h1 h01 h12 hτ hf)).2
  have := hO.lower hta
  have : 0 ≤ (1 - ρ) * (τ - ta) := mul_nonneg (by linarith) (by linarith)
  linarith

/-- **What the lead must cover.** The owner closed at `O tc + λ` at real time `tc`. A fresh copy holding that
serves a present-time read at `τ` at once if the lead covers the offset `m` and the closed timestamp's age,
inflated by drift. -/
theorem serves_if_lead_covers {lead tc τ : ℝ} (hτ : x.t₁ ≤ τ) (htc : tc ≤ τ) (hf : Fresh ρ m C x τ)
    (hl : m + (1 + ρ) * (τ - tc) ≤ lead) : Serves ρ m C O x (O tc + lead) τ := by
  have := (abs_le.1 (fresh_synced hC hO h0 h1 h01 h12 hτ hf)).1
  have := hO.upper htc
  exact ⟨hf, by linarith⟩

end

/-! ## Without the freshness check -/

/-- A clock at half speed: within drift `1/2`. -/
theorem drift_half : Drift (1 / 2) (fun t : ℝ => t / 2) :=
  ⟨fun t t' h => by linarith, fun t t' h => by linarith⟩

/-- Real time itself is within drift `1/2`. -/
theorem drift_id_half : Drift (1 / 2) id :=
  ⟨fun t t' h => by simp only [id]; linarith, fun t t' h => by simp only [id]; linarith⟩

/-- **Unchecked drift misses an acknowledged commit.** The owner's clock is real time; the copy's runs at half
speed, synchronised exactly at time `0`. A commit at `8` is acknowledged at real time `9` with `m = 1`. At real
time `10` the copy reads `5` and would serve a present-time read below the commit. Its freshness bound by then
is `10`, far above `m`, so the check refuses it. -/
theorem unchecked_misses :
    let C : ℝ → ℝ := fun t => t / 2
    let x : Exchange := ⟨0, 0, 0⟩
    Drift (1 / 2) C ∧ Drift (1 / 2) id ∧ (8 : ℝ) + 1 ≤ id 9 ∧ reading C id x 10 < 8 ∧
      ¬ Fresh (1 / 2) 1 C x 10 := by
  refine ⟨drift_half, drift_id_half, by norm_num, ?_, ?_⟩
  · simp only [reading, estimate, rtt, id]; norm_num
  · simp only [Fresh, err, rtt, gain]; norm_num

end Knowledge.Expiry
