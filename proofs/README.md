# Proofs

Lean proofs about the knowledge engine's protocols. Protocols are proved before they are built
([architecture.md](../docs/architecture.md), "Protocols are proved before they are built"), and the model
here is executable so it can serve as an oracle for the Java tests (slice 1, §8.1a).

This is a Lake project of its own, outside the Maven build. These files moved here from
`vexelray-lean-proofs`, where they were written (its commits `4227c09` and `3009697`).

## The knowledge engine's commit protocol

vexelray-knowledge-engine stores every write as a new version stamped with its commit timestamp, and a
reader at snapshot `S` sees the versions at or below `S`. On one node, a single writer, the sequencer,
decides commits in batches: it answers resent commits from their idempotency key, refuses commits past
their deadline (`snapshot + X`), sorts the rest by rank (priority, newer snapshot, earlier proposed
timestamp, trusted client, transaction id), validates them in that order against what is already
accepted, stamps each one above the clock and above every read served on the keys it writes, and appends
them to the log. `KnowledgeProofs/Model.lean` is that protocol, from architecture.md §6 and slice-1 §7.5, as
computable definitions, so it can serve as an oracle for the Java tests. Its header lists the choices it
makes where the design is silent. The proofs cover every execution: any interleaving of clock ticks, reads,
batch decisions and log forces, with any number of batches waiting for their force.

**The log is in timestamp order** (`KnowledgeProofs/Safety.lean`). Commit timestamps strictly increase along the
log and the batches waiting behind it (`log_ordered`), so a changefeed that emits the log in order emits it
in timestamp order. This needs every commit timestamp above the clock, as slice-1 has it.

**Reads are stable and consistent.** A served read returned exactly the versions, on the keys or ranges it
covered, with timestamp at most its own, as the log holds them now, in every later state
(`snapshot_consistent`, `reads_repeatable`). A transaction's reads are such reads at its snapshot. Every
commit appended after a read at `T` that writes a key the read covered has a timestamp above `T`
(`read_stable`). Both need a read to wait until no commit awaiting its force that writes a key the read covers has a
timestamp at or below it (`canServe`). The other commits in flight cannot change what it sees, so it does not wait for
them. At or below the applied watermark (`canRead`) a read of anything may be served (`canServe_of_canRead`).

**No lost updates.** Of two accepted commits that write a common key, the later one's snapshot is at or
above the earlier one's timestamp, so it is never the case that each began before the other committed
(`no_lost_update`). This holds under every configuration.

**Committed always wins.** The log only grows (`log_prefix`). A commit that conflicts with a version already
accepted loses, however it ranks (`committed_wins`). Whatever is accepted later has a higher timestamp than
everything accepted before (`not_overtaken`).

**A batch is deterministic** (`KnowledgeProofs/Batch.lean`). The node's next state and every answer depend only
on the batch's commits, not on the order they arrived in, provided no two share a transaction id
(`prepare_perm`, `step_perm`).

**Resending is safe.** A commit whose idempotency key was decided within the window, added to any batch,
leaves the next state and every other answer as they would have been without it, and is answered with the
original outcome (`resubmit`). Resent alone, it changes nothing at all (`resubmit_alone`).

**A retrying client can starve** (`KnowledgeProofs/Liveness.lean`). The deadline bounds how long a transaction
lives, not how often its client must retry. `starvation` is an execution in which one client retries
forever, each time at the newest snapshot there is, and loses every round: a rival on the same key begins
one tick later, lands in the same batch, ranks first by its newer snapshot, commits, and the client's
commit then conflicts with it. It works for any `X ≥ 2`. Without competition a commit goes through
(`alone_commits`). So the ranking gives the system progress but not each client: one whose transactions
take longer from snapshot to arrival than a competitor's can lose every time. Ranking alone cannot fix
this, since a competitor that lands in an earlier batch wins by "committed always wins" whatever the rank.
A fix has to claim the keys: for example, after a few conflicts the client retries as a short pessimistic
transaction that places write intents on its write set first, like a priority transaction but bounded by
`X`.

**Three readings of the design fail** (`KnowledgeProofs/Counterexamples.lean`). All are executions of the model,
checked by `decide`.

- *Reads that wait only for the clock.* Slice-1 §4 makes a read above the clock wait for the clock. But once
  a batch is stamped and waiting for its force, the clock is already at its timestamps, so a read at one of
  them is served, sees nothing of the batch, and then the batch appears beneath it
  (`clock_wait_not_enough`). A read at `T` must wait until everything stamped at or below `T` that writes what it
  covers is applied, not only for the clock.
- *Reading one item because another was served.* A read waits only for the commits that write what it covers, so one
  served at `T` says nothing of another item at `T`: its commit may still be in flight, and appear beneath
  (`served_is_for_its_item`). Each item is served for itself, or the reader waits for the applied watermark.
- *Honouring a trusted timestamp below the clock.* Architecture.md §6.2 lets a trusted client stamp its
  commit anywhere in `[now − X, now + max_offset]`, pushed only above the reads already served. Slice-1
  §7.5 puts every commit above the clock. Under §6.2's reading the log leaves timestamp order
  (`honour_past_breaks_order`), and worse, a trusted commit that writes a key after another commit did,
  with that commit in its snapshot, gets a version *below* it, so its acknowledged write is never the one
  readers see (`honour_past_hides_write`). Slice-1's reading is the one to keep; §6.2 should say a trusted
  stamp can only move a commit later.

### Clock synchronisation

`KnowledgeProofs/ClockSync.lean` is a separate model, over the reals, of the clocks the protocol relies on: each
runs at a rate within `[1 − ρ, 1 + ρ]` of real time. Its results are the bounds the protocol takes as
given.

**One round trip bounds the offset.** A client sends, the server stamps `s`, the client receives, and its
own clock measured the round trip as `D`. Then the server's clock at receipt lies between `s` and
`s + (1 + g)·D`, where `g = 2ρ/(1 − ρ)` (`server_at_receipt`). Estimating it as `s + D/2`, plus the time
`e` the client has counted since, is off by at most `D/2 + g·(D + e)` (`cristian`). This needs only that
the server stamped between send and receipt, not that the two directions took equal time.

**Predicting the deadline safely.** A client whose estimate is within `E` and whose one-way delay is at
most `L` (real time) must subtract `E + (1 + ρ)·L` from its budget. Then it is never refused for the
deadline unless the delay actually exceeded `L` (`deadline_safe`, `rejected_only_by_delay`). A client
that subtracts nothing for error can be refused with its delay exactly `L`, and the `D/2` of the bound is
then attained (`midpoint_can_miss`).

**Trusted timestamps: honest stamps are fair, the window is not.** A trusted client that stamps its honest
estimate ranks before a server-stamped commit only if that commit arrived less than `E/(1 − ρ)` before it
stamped (`honest_precedence`). But the server accepts any stamp in `[now − X, now + max_offset]`, so a
trusted client that stamps `now − X` ranks ahead of everything stamped in the last `X`, ten seconds by
default, however well its clock is synchronised (`window_admits_advantage`). This is a counterexample to
"precedence can't be gained beyond clock error." The fix is to rank by `max(stamp, now − δ)` for a small
`δ` such as `max_offset`, which caps the advantage at `δ` (`clamped_advantage`), or to narrow the accepted
window's lower end to `now − δ`.

**The HLC leads its physical clock by at most `max_offset`.** A node that refuses timestamps more than
`max_offset` ahead of its physical clock never lets its HLC get further ahead than that, whatever it is
sent (`hlc_lead`). If all physical clocks are within `ε ≤ max_offset` of a common rising envelope, nothing
is ever refused and every HLC stays within `ε` of its own physical clock (`hlc_synchronised`). Both follow
from one lemma: any rising bound that covers the physical clock and every accepted message covers the HLC
(`hlc_bounded`).

**No algorithm does better than `u·(1 − 1/n)`.** When message delays are known only to lie in
`[d − u, d]`, `n` clocks cannot be synchronised to within better than `u·(1 − 1/n)` in the worst case
(`precision_lower_bound`), and two clocks to better than `u/2` (`precision_lower_bound_two`). This is the
bound of Lundelius and Lynch. The proof runs some processes earlier in real time with their clocks set
ahead by the same amount, which no process can detect, and lets the delays absorb the difference. So the
`D/2` term of the round-trip bound is the right shape, and `max_offset` can be no smaller than the delay
uncertainty allows.

### Copies and leading closed timestamps

`KnowledgeProofs/Copies.lean` models architecture.md §11.1.1: one owner and `n` copies. The owner sends one
ordered stream of commits and closed timestamps, and each copy has received some prefix of it, so any copy can
lag or be cut off for any time. With a lead `λ`, the owner stamps every commit at `clock + λ + 1` and may close
up to `clock + λ`. A copy serves a read at `T` once it has received a closed timestamp at or above `T`. Every
clock is its own, kept within `maxOffset` of the owner's, and a commit is acknowledged once the owner's clock is
`maxOffset` past its timestamp (commit wait). The sequencer is abstracted to its timestamp rule.

**Copies' reads are exact.** A read served at any copy returned exactly the versions the owner's log holds at its
timestamp, in every later state (`copy_read_exact`), so two copies never disagree (`copies_agree`) and nothing
appears beneath a read served anywhere. This holds for any lead, including none, and however far a copy lags.

**An acknowledged commit is seen everywhere.** Once a commit is acknowledged, every copy's clock is at or above
its timestamp from then on (`ack_clock`), and a read served at a copy's present time sees it (`acked_seen`,
`read_sees`).

**With a lead of at least `maxOffset`, present-time reads are local** (`present_read_local`). A copy that has
received the owner's latest closed timestamp serves a read at its own present time without waiting.

**Commit wait needs the `maxOffset`** (`no_wait_misses`). Acknowledging a commit when the owner's clock reaches
its timestamp lets a copy whose clock is behind, still within the bound, serve a read at its present time after
the acknowledgement that misses the commit.

### Expiry under drift

`KnowledgeProofs/Expiry.lean` connects `Copies.lean` to the clock model of `ClockSync.lean`. A copy reads the
time as its Cristian estimate of the owner's clock, and is **fresh** while that estimate's error bound,
`D/2 + g·(D + e)` from its own round trip `D` and elapsed time `e`, is at most `maxOffset`. It serves a
present-time read only when fresh and at or below the closed timestamp `K` it holds. The check needs no
message.

**Fresh means synchronised** (`fresh_synced`): the reading is within `maxOffset` of the owner's clock, which is
the bound `Copies.lean` assumes. **Stale stays stale** (`stale_stays_stale`) until the next exchange.

**Owner and copy agree on the expiry within `maxOffset`.** While the copy serves, the owner's clock is at most
`K + maxOffset` (`serves_owner_near`); while it is at most `K − maxOffset`, a fresh copy serves
(`owner_below_serves`).

**A cut-off copy stops by itself** (`cut_off_stops`). Holding a closed timestamp set at real time `t_c` with lead
`λ`, it serves no present-time read after `t_c + (λ + maxOffset)/(1 − ρ)`.

**Commit wait holds in real time** (`acked_reading`): a commit acknowledged once the owner's clock is `maxOffset`
past it is at or below every fresh copy's reading from then on.

**What the lead must cover** (`serves_if_lead_covers`): a fresh copy serves a present-time read at once if
`maxOffset + (1 + ρ)·age ≤ λ`, where `age` is the real time since the owner closed. The lead pays for the offset
and for propagation, inflated by drift.

**Without the check** (`unchecked_misses`), a copy whose clock drifts away serves a present-time read below an
acknowledged commit.

### Moving ownership

`KnowledgeProofs/Handoff.lean` models architecture.md §11.1.4: one unit, any number of nodes, each with its own
clock, timestamp cache and idempotency keys. Only the owner reads and commits. To move the unit, the owner closes
it at a handoff timestamp `H`, which must be at or above every commit in the log, every read it served, and the
previous handoff timestamp; the new owner stamps above `H` and takes over the old owner's idempotency keys. The
sequencer is abstracted to its timestamp rule.

**Log order survives handoffs** (`log_ordered`), across any number of them and whatever the nodes' clocks.

**A handoff never invalidates a read** (`read_exact`). Every read served by any owner, past or present, returned
exactly what the log now holds at its timestamp.

**No commit is decided twice** (`no_double_commit`). No idempotency key is in the unit's log twice.

**Both extra conditions are needed.** The first wording of §11.1.4 asked only that `H` cover the reads the
handing-over owner served. But a node can take the unit over and hand it straight on, having served nothing,
below a read its predecessor served; the next owner's commit then appears beneath that read
(`forget_floor_breaks_read`). And without moving the idempotency keys, a commit resent to the new owner commits
again (`forget_seen_commits_twice`).

### Moving a unit that has copies

`KnowledgeProofs/Moving.lean` combines `Copies.lean` and `Handoff.lean`: one unit whose stream of commits and
closed timestamps goes to copies, and whose ownership moves. Every node can own the unit and is also a copy. The
owner stamps above its lead and the handoff timestamp `H`; a handoff is refused unless `H` is at or above the
previous one, every commit, and the owner's closed timestamp.

**Copies' reads survive handoffs** (`copy_read_exact`, `copies_agree`). Every read served by any copy, under any
owner, returned exactly what the unit's log now holds at its timestamp, across any number of handoffs and
whatever the nodes' clocks.

**The handoff must cover the closed timestamp** (`forget_closed_breaks_read`). Copies' reads are not in the
owner's timestamp cache; the closed timestamp protects them. An owner with a lead closes ahead of its clock, and
a new owner whose clock is behind stamps its first commit at its own `clock + λ + 1`, beneath a read a copy served
under the old owner's promise.

### A leader that is lost

`KnowledgeProofs/Failover.lean` models a replicated shard (slice 7). There is a leader for each term, with a log and a
clock of its own. The next one takes over without the old one's help, and the old one is never told: it goes on serving.
A leader commits a **lease** to the log and serves nothing above it, and its successor commits nothing until its own
clock is `maxOffset` past every earlier leader's lease.

**Raft is taken as given.** The steps allow what Raft guarantees: only the latest leader adds to what is committed, and
a new leader's log is a prefix of an earlier leader's that holds everything committed. Neither is proved here.

**Commit timestamps rise along the log across leaders** (`log_rises`), **no read is changed by a later leader's commit**
(`reads_stay`), whether a leader served it, a replaced one, or a follower beneath a closed timestamp, **and no commit is
applied twice** (`commit_once`). None of these needs a bound on clocks.

**A read sees every commit made before it began** (`acked_seen_after`), at whichever leader, if the two leaders' clocks
are within `maxOffset`. A replaced leader cannot miss one, because by the time its successor commits its lease has run
out.

**Both rules are needed.** Without the lease, a new leader with a slow clock commits beneath a read the old one served
(`no_lease_breaks_read`). If it decides before a record of its own term is committed, it applies a resent commit twice
(`early_decide_twice`). `failover_goes_through` runs one failover that keeps them, so the theorems are not about
nothing.

### Partial copies and per-unit leads

`KnowledgeProofs/Partial.lean` models one shard holding several units, as architecture.md §11.1 has it: one
sequencer with a lead per unit, a closed timestamp per unit, and copies that each hold some of the units and see
the commits restricted to them. A commit is stamped above the clock plus the largest lead among the units it
writes and above each unit's last timestamp. A copy serves a read only if every key it covers is in one of its
units, closed at or above the read.

**Partial copies' reads are exact** (`partial_read_exact`): a copy holding only some units returns exactly what
the whole shard's log holds. Reads at one timestamp on different copies are parts of one snapshot
(`cross_copy_snapshot`), so a transaction can read different units from different copies.

**Each unit's commits are in timestamp order** (`unit_ordered`), **but the shard's log need not be**
(`mixed_leads_unordered`). With different leads, a commit to a leading unit and then one to a trailing unit carry
timestamps in the opposite order to the log.

**Leading stamps must stay out of the HLC** (`hlc_refuses_lead`): a stamp `λ + 1` ahead of the physical clock with
`λ ≥ max_offset` is beyond what `ClockSync.hlcStep` accepts, so a node following §6.2 would refuse it.

### Guards

Slice 2 adds **guards** to a commit (slice-2 §7.4): keys and ranges it relies on without writing them. The
sequencer refuses a commit if anything it writes *or guards* has a version after its snapshot (`Model.lean`'s
`conflicts`). Every result above still holds with them. **Guards hold** (`guards_hold`, in `Safety.lean`): of two
accepted commits where the later one guards a key the earlier one wrote, the earlier one is at or below the later
one's snapshot.

### References never dangle

`KnowledgeProofs/References.lean` puts rows on the log: each entry's **body** says which rows it writes, absent or
present with the entities they reference. The sequencer never looks at bodies. A commit is **well-formed** if it
follows slice-2 §7.4, judged against its transaction's view (the log at or below its snapshot, plus its own
writes): a reference names a row present in that view and guards it; a deleted row has no reference to it in that
view, and the delete guards the range of reverse-index entries for it; and each row written writes its key and its
references' reverse-index entries. `RESTRICT`, `CASCADE` and `SET NULL` all produce well-formed commits.

**No dangling references** (`sound_of_log`, `no_dangling_ref`). In any log in timestamp order whose guards hold,
built from well-formed commits, at every timestamp no reference in a present row names an absent one. Every log
the sequencer produces is such a log.

**The delete's range guard is needed** (`unguarded_dangles`). An insert referring to an entity and a delete of it,
in one batch at one snapshot, write no common key. Without the range guard both commit and the reference dangles;
with it the delete is refused (`guarded_refused`).

### Building an index on a populated table

`KnowledgeProofs/Backfill.lean` models slice-2 §7.7. The index is added at `B` and from then on every commit
maintains it. A backfill writes each row's entry as of `B`, **stamped `B`**, below what has already been applied,
in any order and interleaved with commits. The index is published at `P` once every row present at `B` is
backfilled, and read only at or above `P`. The sequencer is abstracted to its timestamp rule.

**The index is exact once public** (`backfill_exact`): at every `T ≥ P`, an entry `(v, r)` is present exactly
when row `r` has value `v` at `T`. **Index reads are exact and stable** (`index_reads_exact`, `served_stable`):
every index read served was at or above `P`, saw exactly the rows at its timestamp, and the index there never
changes afterwards.

**Publishing early misses rows** (`early_publish_misses`). Published before the backfill is done, the index serves
a read that misses a row.

## Changefeeds and a session's own writes

`KnowledgeProofs/Feed.lean`, for slice 5 (`docs/plans/slice-5-server.md` §6.7), on the commit model. A changefeed
from `T` replays the log, then gives what each log force appends, and sends watermarks. A session begins at or
above its last commit's timestamp.

**A feed gives every entry above `T`, once each, in timestamp order** (`mem_feed`, `feed_nodup`, `feed_ordered`).

**Nothing is missed or repeated at the seam** (`feed_seam`). Replaying the log as it is when the feed starts, then
giving what the log gains afterwards, gives exactly the feed of the later log.

**A watermark is final** (`feed_final`, `feed_after_watermark`). If a read at `W` could be served in some state,
everything the log gains from then on is above `W`. So a feed that has given that state's log and then sends `W` has
given every entry at or below `W` it will ever give. The proof rests on two facts. Batches in flight are above any
servable timestamp. Everything accepted later is above the clock at the time (`run_fresh`).

**Read your writes** (`read_your_writes`). A commit accepted in some state, appended or still waiting for its force,
is seen on every key it writes by any read at a snapshot at or above its timestamp that is served in any later state.

## Claims and commits without a deadline

`KnowledgeProofs/Claims.lean`, for slice 6 (`docs/plans/slice-6-priority-and-embedders.md` §6.1), on the commit model.
A priority transaction claims keys to write, and keys to hold because it relies on them. While its claims stand, no
other commit writes a key they cover, and its own commit has no deadline. Every result above still holds: a claim only
refuses commits. (`committed_wins` gains a third way to lose, `claimed`.)

**Claims are exclusive** (`claims_exclusive`). Two owners' claims, one of them to write, cover no common key.

**What is claimed is not touched** (`claimed_untouched`). While a claim stands, nothing accepted writes a key it covers.

**A claimed commit wins** (`claimed_commit_wins`). If a commit's writes are under its owner's write claims, its guards
are under its owner's claims, and nothing they cover had changed since its snapshot when they were granted, it
commits, in any batch, whatever its rank and however late. Both ways of claiming meet that condition: as the
transaction begins, with the snapshot taken afterwards (`claim_then_snapshot`), and later, checked against its snapshot
(`claim_checked`).

**The exemption ends with the claims.** A commit accepted releases its owner's claims (`commit_releases`), and a commit
whose owner holds none is refused at its deadline (`deadline_still_bounds`). A commit resent after its idempotency key
is forgotten never commits twice if it wrote anything, because its own first commit conflicts with it
(`resent_priority_harmless`).

**Holds are needed** (`unheld_guard_loses`). Claiming only what it writes, a priority transaction loses to a delete of a
row it references. With the hold the delete is refused, and it commits long past its deadline (`held_guard_wins`).

## Coverage of an asynchronous embedding version

`KnowledgeProofs/Coverage.lean`, for slice 6 (§6.4 to §6.6), on the commit model with rows as `References.lean` has
them. Vectors are committed after the entities they are computed from, and a tracker follows the log and reports how
far the version is **covered**.

**A vector matches its entity** (`vector_matches`). If the digest matched at the engine's snapshot and the commit
guards the entity's row, the vector is of the entity's sources as they are at its commit timestamp. This is
`guards_hold`, so embedding needs no protocol change.

**Coverage is sound** (`coverage_sound`, `covered_current`). If the tracker at an applied watermark `A` reports `C`,
then in every snapshot at or above `A`, in any later state, an entity without its current vector had its sources
written or its vector removed after `C`.

**Coverage rises** (`coverage_rises`). No step of the tracker lowers its report, whether it follows a commit, scans, or
forgets its list and scans again.

**A late vector is unseen** (`late_vector_unseen`). A read at `T` misses the vector of an edit at `T`, though the
version is by then covered beyond `T`. So waiting for coverage has to come before the snapshot is taken.

### Not covered

- One node only in the commit model. `Moving.lean` combines copies and handoff for one unit, but leaves out
  owner-side reads and idempotency (`Handoff.lean` has those) and commit wait (`Copies.lean` has it).
  `Partial.lean` has one shard with fixed units, no handoff. No cross-shard commits, and
  commits still in flight at the old owner when it closes are not modelled.
- Raft: `Failover.lean` takes its guarantees as what the steps allow. Nor does it show that a leader is ever elected, or
  model conflicts, claims, or the expiry of idempotency keys.
- Clock synchronisation is linked to the protocol models by reading, not by one proof. The commit model takes
  timestamps and the deadline check as given; `Copies.lean` takes the `maxOffset` bound as given, and
  `Expiry.lean` shows, in the real-valued clock model, that a copy's freshness check provides it.
- The lower bound has no drift, as in Lundelius and Lynch, and assumes the set of runs is closed under the
  shifts. That holds for any deterministic algorithm whose behaviour depends only on its local view.
- `SERIALIZABLE`: the read set is carried but nothing validates it. Unique indexes, deletes as tombstones,
  and garbage collection of old versions are not modelled.
- `resent_priority_harmless` finds the first commit's versions in the log. Garbage collection could remove a deleted
  row's; what refuses the resend then is the deadline, which binds it again once its claims are gone.
- `Claims.lean` does not model a priority transaction's budget or age, only that `release` may come at any time.
- `Coverage.lean` takes a digest to be the sources themselves, so it says nothing of two sources with one digest. Its
  tracker scans the rows at its own position, and work handed to embedders is not modelled.
- The timestamp cache is exact. That a bounded cache with a low-water mark, which only answers higher, keeps
  the results is argued in `KnowledgeProofs/Model.lean`, not proved.
- Expiry of idempotency keys is by lookup only; the model never forgets an entry.
- `References.lean` takes each commit's well-formedness as a hypothesis: the transaction layer (slice-2 T4) is
  what makes commits well-formed, and the proof says that is then enough. Reverse-index consistency is part of it.
- `Backfill.lean` does not model validating a unique index, garbage collection under a running build, or a crash
  during the build (the `$build` row). Its sequencer applies commits one at a time.


## Files

| file | contents |
|---|---|
| `KnowledgeProofs/Model.lean` | the single-node commit protocol as computable definitions: sequencer, timestamp cache, reads, log force |
| `KnowledgeProofs/Safety.lean` | log order is timestamp order; read stability and snapshot consistency; no lost updates; committed always wins; guards hold |
| `KnowledgeProofs/Batch.lean` | a batch's outcome is independent of arrival order; resending a decided commit changes nothing |
| `KnowledgeProofs/Liveness.lean` | a retrying client can lose every round; an uncontended commit goes through |
| `KnowledgeProofs/Counterexamples.lean` | reads that wait only for the clock; reading one item because another was served; trusted timestamps honoured below the clock |
| `KnowledgeProofs/Copies.lean` | an owner and its copies with a leading closed timestamp: copies' reads are exact and agree; commit wait makes an acknowledged commit visible at every copy's present; a lead of `maxOffset` makes present-time reads local; acknowledging without `maxOffset` misses |
| `KnowledgeProofs/Expiry.lean` | a copy's freshness check under drift: it gives `Copies.lean`'s offset bound; owner and copy agree on expiry; a cut-off copy stops; commit wait in real time; what the lead must cover |
| `KnowledgeProofs/Handoff.lean` | moving a unit between owners: log order and reads survive any number of handoffs, no commit is decided twice; the handoff timestamp must not fall, and idempotency keys must move |
| `KnowledgeProofs/Moving.lean` | copies and handoff together: copies' reads survive any number of handoffs; the handoff timestamp must cover the owner's closed timestamp |
| `KnowledgeProofs/Failover.lean` | a replicated shard whose leader is lost and replaced: log order, reads and single application survive any number of leaders; a lease in the log, and a record of the new leader's own, are both needed. Raft is taken as given |
| `KnowledgeProofs/Partial.lean` | one shard of several units with copies of some of them and a lead per unit: partial copies' reads are exact and compose into snapshots; per-unit timestamp order; mixed leads break whole-log order; the HLC refuses leading stamps |
| `KnowledgeProofs/References.lean` | rows and references over the log: with slice 2's guards, references never dangle at any timestamp; a delete without its range guard leaves one dangling |
| `KnowledgeProofs/Backfill.lean` | an index built while writers run, backfilled below the watermark: exact from publication on, reads stable; publishing before the backfill misses rows |
| `KnowledgeProofs/Feed.lean` | changefeeds over the log: every entry above `T` once, in order; replay then live misses nothing; a watermark is final; a session reads its own writes |
| `KnowledgeProofs/Claims.lean` | priority transactions' claims: exclusive, untouched while they stand, and a commit under them wins however late; the deadline binds whoever holds none; without holds it can lose |
| `KnowledgeProofs/Coverage.lean` | asynchronous embedding versions: a guarded vector matches its entity's sources; what the tracker reports is sound and never falls; a read already taken never sees a late vector |
| `KnowledgeProofs/ClockSync.lean` | round-trip offset bound; safe deadline prediction; how much precedence a trusted stamp can gain; the HLC's lead; the Lundelius–Lynch lower bound |
| `Differential.lean` | not a proof: the model as an oracle. Reads histories of model actions on stdin and prints what `Model.lean` does with them, for the Java sequencer's differential test (`knowledge-txn`'s `DifferentialTest`). Commit lines may carry guards (slice 2) and the owner of their claims (slice 6). Run with `lake env lean --run Differential.lean < histories.txt` after a build |

## Building

Lean `v4.33.0` and Mathlib `v4.33.0`, pinned in `lean-toolchain` and `lakefile.toml`. From this directory:

```
lake exe cache get
lake build
```

`lake exe cache get` downloads Mathlib's prebuilt files. Without it, the first build compiles Mathlib
from source.

## Checking the axioms

```
lake env lean AxiomCheck.lean
```

After a build, this walks every declaration in every `KnowledgeProofs` module, not a chosen list. It fails
if any of them depends on an axiom other than `propext`, `Classical.choice` and `Quot.sound`. A `sorry` is
the axiom `sorryAx` and a `native_decide` adds one of its own, so either would fail it. CI runs the build
and this check on every push that touches `proofs/` (`.github/workflows/proofs.yml`).
