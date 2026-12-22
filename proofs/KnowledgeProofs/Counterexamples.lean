import KnowledgeProofs.Safety

/-!
# Knowledge engine: three readings of the design that fail

All are executions of the model in `KnowledgeProofs/Model.lean`, computed by `decide`.

## Reads that wait only for the clock

Slice-1 §4 makes a read at a snapshot above the clock wait for the clock. That is not enough once the
sequencer has stamped a batch but not yet forced and applied it: the clock has already moved up to the
batch's timestamps, so a read at such a timestamp is allowed, and it does not see the batch. When the force
completes, versions appear at or below a read already served.

`clock_wait_not_enough`: commit `w` is stamped `1`, a read of its key at `1` is served and sees nothing, then
the batch is published and the log has a version at `1` on that key. Read stability and snapshot
consistency both fail. With `readsWait`, which makes a read wait until it is below the timestamp of every commit
in flight that writes a key it covers, they hold (`Knowledge.read_stable`, `Knowledge.snapshot_consistent`). The
Java needs the same: a read at `T` waits for those commits, not only for the clock.

## Reading one item because another was served

A read waits only for the commits in flight that write what it covers. So one served at `T` does not mean the
applied watermark has reached `T`, and nothing else may be read at `T` on the strength of it.

`served_is_for_its_item`: with `w`, a write of key `0`, in flight at `1`, a read of key `1` at `1` is served. Key `0`
at `1` shows nothing then, and shows `w`'s version once the batch is published. Each item is served for itself, or
the reader waits for the watermark (`Knowledge.canServe_of_canRead`).

## Honouring a trusted timestamp below the clock

Architecture.md §6.2 lets a trusted client stamp its own commit timestamp within `[now − X, now +
max_offset]`, pushed only above the timestamp cache. Slice-1 §7.5 puts every commit timestamp above the
clock, which makes a stamp below the clock a no-op. With the §6.2 reading (`honourPast`):

* `honour_past_breaks_order`: the log is no longer in timestamp order. An untrusted commit `u` is stamped
  `11`, then a trusted commit `t` stamps `5` (inside `[11 − 10, 11 + max_offset]`) and is appended after it.
* `honour_past_hides_write`: `t` wrote the same key as `u`, after `u` committed, with `u` in its snapshot
  (`11`), and it was acknowledged. But its version is at `5`, below `u`'s, so every reader at `11` or later
  sees `u`'s value: `t`'s write is lost, though no two lifetimes overlapped and validation passed. The
  timestamp cache does not help, because nobody had read the key.

So the slice-1 reading is the one to keep, and §6.2 should say that a trusted stamp is a lower bound that
can only move a commit *later*. At the least, a commit timestamp must be above the transaction's snapshot
and the last timestamp in the log; above the clock implies both.
-/

namespace Knowledge.Counterexample

open Knowledge

/-! ## Reads that wait only for the clock -/

/-- Reads wait for the clock but not for batches in flight. -/
def noWait : Config := { X := 10, W := 600, readsWait := false }

/-- A blind write of key `0` at snapshot `0`. -/
def w : Commit := ⟨0, 0, 0, 0, false, false, [], [0], [], none⟩

/-- Decide `w`; serve a read of key `0` at `1`; publish. -/
def torn : State :=
  exec noWait .publish (exec noWait (.read (.key 0) 1) (exec noWait (.prepare [w]) State.init))

theorem torn_reach : Reach noWait torn := ((Reach.init.step _).step _).step _

theorem torn_facts :
    (prepare noWait State.init [w]).2 = [(w, .committed 1)] ∧
      ⟨.key 0, 1, []⟩ ∈ torn.served ∧ visible torn.log (.key 0) 1 = [(0, 1)] := by
  decide

/-- **Waiting for the clock is not enough.** Some execution serves a read that does not show what the log
later holds at its timestamp. -/
theorem clock_wait_not_enough :
    ∃ s, Reach noWait s ∧ ∃ sv ∈ s.served, sv.result ≠ visible s.log sv.item sv.ts :=
  ⟨torn, torn_reach, ⟨.key 0, 1, []⟩, torn_facts.2.1, by rw [torn_facts.2.2]; decide⟩

/-! ## Reading one item because another was served -/

/-- The design's protocol: a read waits for the batches in flight that write what it covers. -/
def waits : Config := { X := 10, W := 600 }

/-- Decide `w`, and serve a read of key `1` at `1`. -/
def other : State := exec waits (.read (.key 1) 1) (exec waits (.prepare [w]) State.init)

/-- **A read served says nothing of another item.** With a write of key `0` in flight at `1`, a read of key `1` at `1`
is served, one of key `0` is not, and what key `0` shows at `1` changes when the batch is published. -/
theorem served_is_for_its_item :
    Reach waits other ∧ (⟨.key 1, 1, []⟩ : Served) ∈ other.served ∧ canServe waits other (.key 0) 1 = false ∧
      canRead waits other 1 = false ∧ visible other.log (.key 0) 1 = [] ∧
      visible (exec waits .publish other).log (.key 0) 1 = [(0, 1)] :=
  ⟨(Reach.init.step _).step _, by decide, by decide, by decide, by decide, by decide⟩

/-! ## Honouring a trusted timestamp below the clock -/

/-- Trusted stamps are honoured below the clock. -/
def past : Config := { X := 10, W := 600, honourPast := true }

/-- An untrusted blind write of key `0`, arriving at `10`. -/
def u : Commit := ⟨1, 1, 10, 10, false, false, [], [0], [], none⟩

/-- A trusted blind write of key `0` at snapshot `11`, stamping `5`. -/
def t : Commit := ⟨2, 2, 11, 5, true, false, [], [0], [], none⟩

/-- `u` decided and published at clock `10`. -/
def before : State := exec past .publish (exec past (.prepare [u]) (exec past (.tick 10) State.init))

/-- Then `t` decided and published. -/
def after : State := exec past .publish (exec past (.prepare [t]) before)

theorem after_reach : Reach past after :=
  ((((Reach.init.step _).step _).step _).step _).step _

theorem past_facts :
    before.clock = 11 ∧ before.log = [u.entry 11] ∧
      (prepare past before [t]).2 = [(t, .committed 5)] ∧
      after.log = [u.entry 11, t.entry 5] := by
  decide

/-- **Honouring a past stamp breaks log order.** -/
theorem honour_past_breaks_order :
    ∃ s, Reach past s ∧ ¬ s.log.Pairwise (fun a b => a.ts < b.ts) :=
  ⟨after, after_reach, by rw [past_facts.2.2.2]; decide⟩

/-- **Honouring a past stamp loses an acknowledged write.** `t` committed after `u`, on the same key, with
`u` in its snapshot, yet at every timestamp from `11` on a reader sees `u`'s version as the newest. -/
theorem honour_past_hides_write :
    (prepare past before [t]).2 = [(t, .committed 5)] ∧ u.entry 11 ∈ before.log ∧
      t.snapshot = 11 ∧
      ∀ T, 11 ≤ T → visible after.log (.key 0) T = [(0, 11), (0, 5)] := by
  refine ⟨past_facts.2.2.1, by rw [past_facts.2.1]; simp, rfl, fun T hT => ?_⟩
  rw [past_facts.2.2.2]
  have h5 : 5 ≤ T := le_trans (by norm_num) hT
  simp [visible, versions, Commit.entry, u, t, ReadItem.covers, hT, h5]

end Knowledge.Counterexample
