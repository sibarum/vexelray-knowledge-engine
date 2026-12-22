import KnowledgeProofs.Safety

/-!
# Knowledge engine: references never dangle

Slice 2 makes every `Ref<T>` field a foreign key (slice-2 §7.4). Under `SNAPSHOT`, two transactions that do not
write a common key can both commit, so a transaction inserting a reference to `t` and a concurrent one deleting
`t` would leave a reference to nothing. Slice 2 closes the gap with **guards**: keys and ranges a commit relies on
without writing them, validated by the sequencer like writes (`KnowledgeProofs/Model.lean`, `conflicts`).

* A row written with a reference to `t` **guards `t`'s row**: if anything writes it after the snapshot, the commit
  conflicts.
* A delete of `t` **guards the range of `t`'s reverse-index entries**, where every reference to `t` writes an
  entry: if a reference to `t` is written after the snapshot, the delete conflicts.

This file proves that this is enough. Rows are entities whose value is absent (never written, or deleted) or
present with the entities it references. Which rows an entry writes, and with what values, is its **body**; the
sequencer never looks at bodies, only at the keys each entry writes and guards. A commit is **well-formed** (`WF`)
if it follows the transaction layer's rules of slice-2 §7.4, judged against what its transaction saw: the log's
entries at or below its snapshot, plus its own writes.

* `sound_of_log`: in any log in timestamp order whose later entries' guards hold against earlier entries' writes,
  if every entry is well-formed, then at every timestamp `T` every reference in a present row names a present row.
* `no_dangling_ref`: every log the sequencer of `KnowledgeProofs/Model.lean` produces is such a log
  (`log_ordered`, `guards_hold`), so references never dangle at any snapshot.
* `unguarded_dangles`: a delete that does not guard its reverse-index range commits beside an insert of a
  reference to what it deletes, and leaves the reference dangling. With the guard it is refused
  (`guarded_refused`).

What the delete rules do is the transaction layer's business, and all three produce well-formed commits:
`RESTRICT` finds no reference at its snapshot and deletes; `CASCADE` deletes every referring row in the same
commit; `SET NULL` rewrites each one without the reference. Each guards the same range.

## Choices the model makes

* One reference list per row stands for all of a row's reference columns.
* Keys are given by an encoding `Enc`. It only has to put every reverse-index entry for `t` inside `t`'s guarded
  range; keys may collide, which only adds conflicts. Slice 1's key encoding gives the real one: an index entry's
  key begins with the referenced ID, so `t`'s entries are one range.
* A transaction's view is the log's entries at or below its snapshot. By `snapshot_consistent` and `read_stable`
  that is exactly what its reads at its snapshot returned.
-/

namespace Knowledge

/-- A row's value: absent (never written, or deleted), or present with the entities it references. -/
abbrev Val := Option (List ℕ)

/-- Where rows and reverse-index entries live among the keys. -/
structure Enc where
  /-- The key of entity `r`'s row. -/
  row : ℕ → Key
  /-- The key of the reverse-index entry for a reference from `r` to `t`, as `rev t r`. -/
  rev : ℕ → ℕ → Key
  /-- The guard a delete of `t` takes: the range of `t`'s reverse-index entries. -/
  revRange : ℕ → ReadItem
  covers_rev : ∀ t r, (revRange t).covers (rev t r) = true

/-- What each entry writes, row by row. The sequencer never looks at it. -/
abbrev Body := Entry → List (ℕ × Val)

/-- Row `r`'s value after entry `e`, if it was `v` before. -/
def apply1 (body : Body) (r : ℕ) (v : Val) (e : Entry) : Val :=
  match (body e).lookup r with
  | some w => w
  | none => v

/-- Row `r`'s value after the entries of `l`, in order. -/
def rowIn (body : Body) (l : List Entry) (r : ℕ) : Val := l.foldl (apply1 body r) none

/-- No reference in a present row names an absent one. -/
def Sound (body : Body) (l : List Entry) : Prop :=
  ∀ r refs, rowIn body l r = some refs → ∀ t ∈ refs, (rowIn body l t).isSome

/-- An entry writes the keys its body says: each row it writes, and the reverse-index entry of each reference in
a row it writes. -/
structure Indexed (enc : Enc) (body : Body) (e : Entry) : Prop where
  writes_row : ∀ r v, (body e).lookup r = some v → enc.row r ∈ e.writes
  writes_rev : ∀ r refs t, (body e).lookup r = some (some refs) → t ∈ refs → enc.rev t r ∈ e.writes

/-- What entry `e`'s transaction saw: the entries before it at or below its snapshot, then its own writes. -/
def view (P : List Entry) (e : Entry) : List Entry := P.filter (fun a => decide (a.ts ≤ e.snapshot)) ++ [e]

/-- Slice-2 §7.4's rules for a commit appended after `P`: a reference names a row present in its view, and
guards it; a deleted row has no reference to it in its view, and the delete guards its reverse-index range. -/
structure WF (enc : Enc) (body : Body) (P : List Entry) (e : Entry) : Prop extends Indexed enc body e where
  ref_present : ∀ r refs t, (body e).lookup r = some (some refs) → t ∈ refs → (rowIn body (view P e) t).isSome
  ref_guard : ∀ r refs t, (body e).lookup r = some (some refs) → t ∈ refs →
    e.guards.any (·.covers (enc.row t)) = true
  del_unref : ∀ t, (body e).lookup t = some none → ∀ r refs, rowIn body (view P e) r = some refs → t ∉ refs
  del_guard : ∀ t, (body e).lookup t = some none → enc.revRange t ∈ e.guards

theorem rowIn_snoc (body : Body) (l : List Entry) (e : Entry) (r : ℕ) :
    rowIn body (l ++ [e]) r = apply1 body r (rowIn body l r) e := by
  simp [rowIn, List.foldl_append]

/-- If dropping the entries `p` rejects changes row `r`'s value, one of them wrote that value. -/
theorem rowIn_filter (body : Body) (p : Entry → Bool) (r : ℕ) (l : List Entry)
    (hne : rowIn body l r ≠ rowIn body (l.filter p) r) :
    ∃ d ∈ l, p d = false ∧ (body d).lookup r = some (rowIn body l r) := by
  induction l using List.reverseRecOn with
  | nil => simp at hne
  | append_singleton l d ih =>
    cases hd : (body d).lookup r with
    | some w =>
      cases hp : p d with
      | false => exact ⟨d, by simp, hp, by simp [rowIn_snoc, apply1, hd]⟩
      | true => simp [List.filter_append, hp, rowIn_snoc, apply1, hd] at hne
    | none =>
      have hl : rowIn body (l ++ [d]) r = rowIn body l r := by simp [rowIn_snoc, apply1, hd]
      have hf : rowIn body ((l ++ [d]).filter p) r = rowIn body (l.filter p) r := by
        cases hp : p d <;> simp [List.filter_append, hp, rowIn_snoc, apply1, hd]
      rw [hl, hf] at hne
      obtain ⟨d', hd', hp', hl'⟩ := ih hne
      exact ⟨d', by simp [hd'], hp', by rw [hl]; exact hl'⟩

/-- Appending a well-formed entry whose guards hold keeps the rows sound. -/
theorem sound_snoc (enc : Enc) (body : Body) {P : List Entry} {e : Entry} (hP : Sound body P)
    (hidx : ∀ d ∈ P, Indexed enc body d) (hwf : WF enc body P e)
    (hg : ∀ d ∈ P, guarded e.guards d.writes = true → d.ts ≤ e.snapshot) :
    Sound body (P ++ [e]) := by
  intro r refs hr t ht
  rw [rowIn_snoc] at hr ⊢
  cases hre : (body e).lookup r with
  | some w =>
    -- `e` wrote `r`: the reference was checked against `e`'s view, and `t`'s row was guarded
    simp only [apply1, hre] at hr
    subst hr
    have hex := hwf.ref_present r refs t hre ht
    simp only [view] at hex
    rw [rowIn_snoc] at hex
    cases het : (body e).lookup t with
    | some w' => simpa [apply1, het] using hex
    | none =>
      simp only [apply1, het] at hex ⊢
      by_contra hns
      have hne : rowIn body P t ≠ rowIn body (P.filter (fun a => decide (a.ts ≤ e.snapshot))) t := by
        intro heq
        rw [heq] at hns
        exact hns hex
      obtain ⟨d, hd, hpd, hdl⟩ := rowIn_filter body _ t P hne
      have hlt : e.snapshot < d.ts := by simpa using hpd
      have hw : enc.row t ∈ d.writes := (hidx d hd).writes_row t _ hdl
      have hgd : guarded e.guards d.writes = true := by
        simp only [guarded, List.any_eq_true]
        exact ⟨_, hw, List.any_eq_true.1 (hwf.ref_guard r refs t hre ht)⟩
      have := hg d hd hgd
      omega
  | none =>
    -- `r` was already present: only a delete of `t` by `e` could break it, and that was guarded
    simp only [apply1, hre] at hr
    have hPt := hP r refs hr t ht
    cases het : (body e).lookup t with
    | none => simpa [apply1, het] using hPt
    | some w' =>
      cases w' with
      | some _ => simp [apply1, het]
      | none =>
        exfalso
        have hdel := hwf.del_unref t het
        by_cases heq : rowIn body P r = rowIn body (P.filter (fun a => decide (a.ts ≤ e.snapshot))) r
        · apply hdel r refs _ ht
          simp only [view]
          rw [rowIn_snoc]
          simp only [apply1, hre]
          rw [← heq]
          exact hr
        · obtain ⟨d, hd, hpd, hdl⟩ := rowIn_filter body _ r P heq
          rw [hr] at hdl
          have hlt : e.snapshot < d.ts := by simpa using hpd
          have hw : enc.rev t r ∈ d.writes := (hidx d hd).writes_rev r refs t hdl ht
          have hgd : guarded e.guards d.writes = true := by
            simp only [guarded, List.any_eq_true]
            exact ⟨_, hw, _, hwf.del_guard t het, enc.covers_rev t r⟩
          have := hg d hd hgd
          omega

/-- **References never dangle, in any log that respects its guards.** In a log in timestamp order, where every
entry's guards hold against the entries before it and every entry is well-formed, the rows at every timestamp `T`
(the entries at or below `T`) have no reference to an absent row. -/
theorem sound_of_log (enc : Enc) (body : Body) (l : List Entry)
    (hord : l.Pairwise (fun a b => a.ts < b.ts))
    (hguard : l.Pairwise (fun a b => guarded b.guards a.writes = true → a.ts ≤ b.snapshot))
    (hwf : ∀ P e Q, l = P ++ e :: Q → WF enc body P e) (T : Ts) :
    Sound body (l.filter (fun a => decide (a.ts ≤ T))) := by
  induction l using List.reverseRecOn generalizing T with
  | nil => intro r refs h; simp [rowIn] at h
  | append_singleton P e ih =>
    obtain ⟨hordP, -, hordE⟩ := List.pairwise_append.1 hord
    obtain ⟨hguardP, -, hguardE⟩ := List.pairwise_append.1 hguard
    have hwfP : ∀ P' e' Q', P = P' ++ e' :: Q' → WF enc body P' e' := fun P' e' Q' h =>
      hwf P' e' (Q' ++ [e]) (by rw [h]; simp)
    have hidx : ∀ d ∈ P, Indexed enc body d := fun d hd => by
      obtain ⟨s, t, h⟩ := List.append_of_mem hd
      exact (hwfP s d t h).toIndexed
    by_cases hT : e.ts ≤ T
    · have hall : P.filter (fun a => decide (a.ts ≤ T)) = P :=
        List.filter_eq_self.2 fun a ha => by
          have := hordE a ha e (by simp)
          simp only [decide_eq_true_eq]
          omega
      have hP : Sound body P := hall ▸ ih hordP hguardP hwfP T
      have hs := sound_snoc enc body hP hidx (hwf P e [] (by simp))
        (fun d hd hg => hguardE d hd e (by simp) hg)
      simpa [List.filter_append, hT, hall] using hs
    · simpa [List.filter_append, hT] using ih hordP hguardP hwfP T

/-- **No dangling references (slice-2 §7.4).** In every state the sequencer reaches, if every commit in the log
followed the reference rules against its own view, then at every timestamp no reference in a present row names an
absent one. -/
theorem no_dangling_ref {cfg : Config} {s : State} (hp : cfg.honourPast = false) (h : Reach cfg s)
    (enc : Enc) (body : Body) (hwf : ∀ P e Q, s.log = P ++ e :: Q → WF enc body P e) (T : Ts) :
    Sound body (s.log.filter (fun a => decide (a.ts ≤ T))) :=
  sound_of_log enc body s.log ((log_ordered hp h).sublist (List.sublist_append_left _ _))
    ((guards_hold h).sublist (List.sublist_append_left _ _)) hwf T

/-! ## Without the range guard -/

namespace Dangling

/-- Row `r` at key `2r`; every reference to `t` at key `2t + 1`, which a delete of `t` guards. -/
def enc : Enc := ⟨fun r => 2 * r, fun t _ => 2 * t + 1, fun t => .key (2 * t + 1), by simp [ReadItem.covers]⟩

def cfg0 : Config := { X := 10, W := 600 }

/-- Creates entity `1`, with no references. -/
def create : Commit := ⟨0, 0, 0, 0, false, false, [], [2], [], none⟩

/-- Creates entity `2` referencing `1`: writes its row and the reverse-index entry, and guards `1`'s row. -/
def refer : Commit := ⟨1, 1, 1, 0, false, false, [], [4, 3], [.key 2], none⟩

/-- Deletes entity `1` without guarding the references to it. -/
def unguarded : Commit := ⟨2, 2, 1, 0, false, false, [], [2], [], none⟩

/-- Deletes entity `1`, guarding the references to it. -/
def guardedDel : Commit := ⟨2, 2, 1, 0, false, false, [], [2], [.key 3], none⟩

/-- The rows each commit writes, by transaction id. -/
def body : Body := fun e =>
  if e.id = 0 then [(1, some [])] else if e.id = 1 then [(2, some [1])] else if e.id = 2 then [(1, none)] else []

/-- Create `1`; then, both at snapshot `1`, refer to it and delete it in one batch. -/
def before : State := run cfg0 State.init [.prepare [create], .publish, .tick 1]

def dangling : State := run cfg0 before [.prepare [refer, unguarded], .publish]

theorem dangling_reach : Reach cfg0 dangling := reach_run (reach_run .init _) _

/-- **A delete without its range guard leaves a reference dangling.** Both commits pass validation (neither
writes a key the other writes, and the reference's guard on `1`'s row is validated first, before the delete is
accepted), and at timestamp `4` entity `2` references entity `1`, which is gone. Every rule of `WF` but
`del_guard` holds for the delete. -/
theorem unguarded_dangles :
    (prepare cfg0 before [refer, unguarded]).2 = [(refer, .committed 3), (unguarded, .committed 4)] ∧
      ¬ Sound body (dangling.log.filter (fun a => decide (a.ts ≤ 4))) := by
  refine ⟨by decide, fun h => ?_⟩
  have := h 2 [1] (by decide) 1 (by simp)
  revert this
  decide

/-- **With the guard, the delete is refused.** -/
theorem guarded_refused :
    (prepare cfg0 before [refer, guardedDel]).2 = [(refer, .committed 3), (guardedDel, .conflict)] := by
  decide

end Dangling

end Knowledge
