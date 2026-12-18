# 0005. A commit index written before the entries it covers outlived them

- **Found:** 2026-12-18, milestone 7, by the cluster simulator with fsync-failure faults
- **Component:** `tars-raft`, `RaftCore.takeReady`
- **Severity:** safety. A restarted follower took old, never-committed entries as committed, and would have
  applied them. Present since milestone 5; the new disk faults made it likely enough to find.

## 1. Symptom

`state machine safety: node 4 has committed up to 214, but its log differs from what was committed before`, in
2 of 8,000 seeds.

## 2. Seed and plan

`tars-sim replay --seed 2141` (also 9292), on the code before the fix. A `sync-fail 4 for 0.652s` fault hits
node 4 just after it rejoins.

## 3. Timeline

1. Node 4 led term 1 alone for a while and wrote entries 212 to 214 of term 1 that never committed.
2. Node 1 leads term 2, with entries 212 to 215 of term 2 committed through 214. It sends them to node 4.
3. Node 4 takes the new term, replaces its 212 to 214 with node 1's, and sets its commit index to 214. Its
   records for this step are, in order: HARD_STATE(term 2, commit 214), then the four entries.
4. The log's group commit writes the HARD_STATE in one flush, which succeeds, and the entries in the next,
   whose fsync fails. Node 4 stops, as it must (design 7.7), and restarts.
5. On disk: commit 214, and the old term-1 entries at 212 to 214. Restart takes the commit index from the
   hard state, capped at the log's end, which is 214. Node 4 now holds term-1 entries as committed.

## 4. Root cause

`takeReady` put the hard state first, on the claim that replay reads the two kinds independently. Replay
does, but durability is ordered: a record on disk implies only that the records before it are. A commit
index is a promise about entries, so it must come after them. A crash that keeps a prefix of one flush could
do the same; failed fsyncs split the flushes and made it likely.

## 5. Fix

The hard state goes after the step's entries and marks. A durable commit index then covers only entries on
disk before it. A core test pins the order; seeds 2141 and 9292 pass, as do 10,000 seeds. The reorder
had a cost: a mark could now be durable before the hard state written with it, which bug 0006 exposed.

## 6. Lesson

"Order is free" is a claim about the reader. Check it against the writer's failure model too: what a crash
or a failed flush can keep is a prefix.
