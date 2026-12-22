# Postmortem 1. A commit index outlived its entries, and the fix deleted a term

- **Date:** 2026-12-18, milestone 7
- **Impact:** none outside development. Had either bug shipped, a node restarting after a failed fsync could
  have applied entries that were never committed (bug 1), or forgotten its term and voted twice in one term
  (bug 2). Both break Raft's safety, the one property a consensus system must never lose.
- **Write-ups:** [bug 0005](../bugs/0005-hard-state-written-before-its-entries.md),
  [bug 0006](../bugs/0006-segments-dropped-before-the-hard-state-was-durable.md)

## What happened

Milestone 7 added disk faults to the cluster simulator, among them `sync-fail`: an fsync that fails, after
which a correct node stops and restarts (design 7.7). Within the day, the simulator found a safety bug that had
been in the code since milestone 5. It was fixed by reordering two records. The reordering exposed a second
safety bug, which the next run of the simulator found the same day.

## Timeline

1. **Milestone 5.** `RaftCore.takeReady` hands the log each step's records with the hard state (term, vote,
   commit index) first and the entries after, on the reasoning that log replay reads the two kinds
   independently, so their order does not matter.
2. **Milestone 7, `sync-fail` added.** 2 of 8,000 seeds fail "state machine safety". A follower wrote a commit
   index of 214 in one flush; the entries that index covered went in the next flush, whose fsync failed. On
   restart the follower held its old, never-committed entries at 212 to 214 under a commit index that said
   they were committed.
3. **Fix 1.** The hard state now goes after the step's entries and snapshot marks, so a durable commit index
   only ever covers entries already on disk. The two seeds and 10,000 more pass.
4. **Next run, with snapshots.** 1 of 10,000 seeds fails "monotonic term: node 3's disk went from term 2 to 0".
   A snapshot mark was flushed on its own, ahead of the hard state now written after it. Once the mark was
   durable, the node deleted every older log segment, which the mark made unnecessary, including the one
   holding the only durable copy of the node's term and vote. The next flush, carrying the new hard state,
   failed.
5. **Fix 2.** A batch of records that contains a mark is tracked by its *last* record: older segments are
   deleted only once the whole batch, hard state included, is durable. Seed 8020 and 10,000 more pass.

## Root cause

One assumption, twice: that the order of records does not matter because the reader treats them
independently. The reader does, but durability is ordered: a log on disk after a crash or a failed fsync holds
a *prefix* of what was written. Every record is a promise that the records before it exist, and nothing more.

- Bug 1: a commit index is a promise about entries, so it must follow them.
- Bug 2: deleting a segment deletes everything in it, not just the entries the deletion is about. Before fix 1
  the hard state always came first and so was flushed no later than the mark, which hid this rule.

## What detected it

The cluster simulator's invariant checker, which runs after every event. Bug 1 tripped "state machine
safety" (a node's committed prefix changed); bug 2 tripped "monotonic term" (a node's durable term went
backwards). Neither would have shown in an ordinary test: each needs a failed fsync at one exact flush
boundary. Without the invariant checks, both would have surfaced, if ever, as a rare linearizability failure
much later, far from the cause.

## What changed

- The record order in `takeReady` is pinned by a unit test: a record may promise only what precedes it.
- Old segments are deleted only once the whole batch that made them unnecessary is durable, which no longer
  depends on the order of records within the batch.
- The lesson shaped later changes to the log: when a change reorders or rewrites what reaches the disk, list
  what relied on the old behaviour, and crash at every disk operation in a unit test rather than trust random
  seeds to find the one step that matters. ADR 0060 (preallocated log segments) was checked that way, with
  preallocation on and with group commit off.
