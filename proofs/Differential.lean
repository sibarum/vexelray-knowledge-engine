import KnowledgeProofs.Model
import KnowledgeProofs.Feed

/-!
# The model as an oracle for the Java sequencer

Reads histories of model actions on standard input and prints what `KnowledgeProofs/Model.lean` does with each,
using the model's own `prepare`, `serve` and `publish`, nothing re-implemented. The Java differential test
(`knowledge-txn`'s `DifferentialTest`) runs the same histories through the Java sequencer and compares the output
line for line. Run from `proofs/`:

    lake env lean --run Differential.lean < histories.txt

Input, one action per line (slice 1 plan §8.1a):

    config X W              start a history: a fresh node, deadline X, idempotency window W, reads wait
    tick d                  physical time advances by d
    readkey k T             a read of key k at T
    readrange lo hi T       a read of keys lo..hi at T
    prepare n               a batch of the n commits on the next n lines:
    commit id idem snapshot stamp trusted priority t...     trusted and priority are 0 or 1; each t is
                            a key written (`k`), a key guarded (`gk`) or a range guarded (`glo-hi`), slice 2 §7.4,
                            or the owner of the claims it commits under (`o7`), slice 6
    claim o S t...          priority transaction o asks for claims, all or none (slice 6): S is its snapshot, or `-`
                            as it begins; each t claims keys to write (`wk`, `wlo-hi`) or to hold (`hk`, `hlo-hi`)
    release o               priority transaction o ends, and its claims go
    publish                 the log force completes
    subscribe f T           changefeed f starts, from T (slice 5): it replays the log as it is now, then takes
                            what each later force appends
    feed f                  what changefeed f has given so far, and its watermark
    end                     end of the history

Output, one line per action that has one:

    decided id=o ...        each commit's outcome in the order decided: c<ts> committed, x conflict, e expired,
                            l claimed by another transaction
    granted, or refused     the answer to a claim
    served k:ts ...         the newest version per key the read saw, by key; or `waiting` if it was not served
    fed f id@ts,... wm=<W>  the feed's entries, the replay then the live part (`feed_seam`), and the highest
                            timestamp a read of anything could be served at now (`canRead`), or T if none is higher
    end clock=<n> log=id@ts,...
-/

open Knowledge

/-- The words of a line. -/
def words (l : String) : List String := (l.splitOn " ").filter (· ≠ "")

def showOutcome : Outcome → String
  | .committed ts => s!"c{ts}"
  | .conflict => "x"
  | .expired => "e"
  | .claimed => "l"

/-- The newest timestamp of each key among `vs`, by key. -/
def newest (vs : List (ℕ × ℕ)) : List (ℕ × ℕ) :=
  let keys := ((vs.map Prod.fst).eraseDups).insertionSort (· ≤ ·)
  keys.map fun k => (k, (vs.filter (·.1 == k)).foldl (fun m p => max m p.2) 0)

/-- A guard token without its `g`, or a claim's without its `w` or `h`: `k` guards key `k`, `lo-hi` the keys `lo..hi`. -/
def parseGuard (w : String) : ReadItem :=
  match w.splitOn "-" with
  | [lo, hi] => .range lo.toNat! hi.toNat!
  | _ => .key w.toNat!

def parseCommit (l : String) : Option Commit :=
  match words l with
  | "commit" :: id :: idem :: snap :: stamp :: tr :: pr :: rest =>
    let guards := (rest.filter (·.startsWith "g")).map fun w => parseGuard (w.drop 1).toString
    let keys := (rest.filter fun w => !w.startsWith "g" && !w.startsWith "o").map String.toNat!
    let owner := (rest.find? (·.startsWith "o")).map fun w => (w.drop 1).toString.toNat!
    some ⟨id.toNat!, idem.toNat!, snap.toNat!, stamp.toNat!, tr == "1", pr == "1", [], keys, guards, owner⟩
  | _ => none

/-- What a claim token asks for. -/
def parseWant (w : String) : ReadItem × ClaimKind :=
  (parseGuard (w.drop 1).toString, if w.startsWith "w" then .write else .hold)

/-- The highest timestamp a read of anything could be served at in `s`, by the model's own `canRead`; 0 if none. -/
def watermark (cfg : Config) (s : State) : ℕ :=
  ((List.range (s.clock + 1)).reverse.find? (canRead cfg s ·)).getD 0

/-- A changefeed: its number, its start `T`, and how long the log was when it started. -/
structure Tap where
  id : ℕ
  T : ℕ
  len : ℕ

/-- Runs the lines, from a node in state `s` under `cfg` with feeds `fs`, appending output lines to `out`. -/
partial def run (cfg : Config) (s : State) (fs : List Tap) (out : Array String) : List String → Array String
  | [] => out
  | l :: rest =>
    match words l with
    | ["config", x, w] => run { X := x.toNat!, W := w.toNat! } State.init [] out rest
    | ["tick", d] => run cfg (exec cfg (.tick d.toNat!) s) fs out rest
    | ["readkey", k, t] => read cfg s fs out rest (.key k.toNat!) t.toNat!
    | ["readrange", lo, hi, t] => read cfg s fs out rest (.range lo.toNat! hi.toNat!) t.toNat!
    | ["prepare", n] =>
      let b := (rest.take n.toNat!).filterMap parseCommit
      let (s', outcomes) := prepare cfg s b
      let line := " ".intercalate (outcomes.map fun (c, o) => s!"{c.id}={showOutcome o}")
      run cfg s' fs (out.push s!"decided {line}") (rest.drop n.toNat!)
    | ["publish"] => run cfg (publish s) fs out rest
    | "claim" :: o :: snap :: ts =>
      let S := if snap == "-" then none else some snap.toNat!
      let wants := ts.map parseWant
      let answer := if grantable s S (claimsOf o.toNat! wants) then "granted" else "refused"
      run cfg (exec cfg (.claim o.toNat! S wants) s) fs (out.push answer) rest
    | ["release", o] => run cfg (exec cfg (.release o.toNat!) s) fs out rest
    | ["subscribe", f, t] => run cfg s (⟨f.toNat!, t.toNat!, s.log.length⟩ :: fs) out rest
    | ["feed", f] =>
      match fs.find? (·.id == f.toNat!) with
      | some sub =>
        -- The replay of the log as it was at the start, then what it has gained since: `feed_seam`.
        let given := feed (s.log.take sub.len) sub.T ++ feed (s.log.drop sub.len) sub.T
        let line := ",".intercalate (given.map fun e => s!"{e.id}@{e.ts}")
        run cfg s fs (out.push s!"fed {sub.id} {line} wm={max sub.T (watermark cfg s)}") rest
      | none => run cfg s fs out rest
    | ["end"] =>
      let log := ",".intercalate (s.log.map fun e => s!"{e.id}@{e.ts}")
      run cfg s fs (out.push s!"end clock={s.clock} log={log}") rest
    | _ => run cfg s fs out rest
where
  read (cfg : Config) (s : State) (fs : List Tap) (out : Array String) (rest : List String) (r : ReadItem)
      (t : ℕ) : Array String :=
    if canServe cfg s r t then
      let seen := " ".intercalate ((newest (visible s.log r t)).map fun (k, ts) => s!"{k}:{ts}")
      run cfg (serve cfg s r t) fs (out.push (if seen.isEmpty then "served" else s!"served {seen}")) rest
    else
      run cfg s fs (out.push "waiting") rest

def main : IO Unit := do
  let input ← (← IO.getStdin).readToEnd
  let lines := input.splitOn "\n"
  for l in run { X := 10, W := 600 } State.init [] #[] lines do
    IO.println l
