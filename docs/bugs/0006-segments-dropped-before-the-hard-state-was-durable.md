# 0006. Old log segments were deleted before the hard state that replaced them was durable

- **Found:** 2026-12-18, milestone 7, by the cluster simulator with fsync-failure faults
- **Component:** `tars-node`, `RaftNode.persist` and `onDurable`
- **Severity:** safety. A restarted follower forgot its term and vote (term 2 became 0), so it could have
  voted twice in one term.

## 1. Symptom

`monotonic term: node 3's disk went from term 2 to 0`, in 1 of 10,000 seeds.

## 2. Seed and plan

`tars-sim replay --seed 8020`, on the code before the fix. A `sync-fail 3 for 2.435s` fault strikes node 3
while it catches up by snapshot.

## 3. Timeline

1. Node 3 restarts after a failed fsync. Its log is segments 73 to 78; the term and vote (term 2) are in a
   `HARD_STATE` record in one of 73 to 77, and 78 holds nothing durable.
2. It receives a snapshot at index 1313 and installs it. The core writes `SNAPSHOT_MARK(1313)` then
   `HARD_STATE(term 2)`, both into segment 78 (ADR 0049).
3. Group commit flushes the mark on its own, since the log was idle when it was appended. The mark is durable,
   so the node deletes segments 73 to 77: every entry in them is covered by the mark.
4. The next flush, with the hard state, fails its fsync. Node 3 stops and restarts.
5. On disk: segment 78 with the mark and no hard state. The node starts in term 0 with no vote.

## 4. Root cause

Deleting a segment deletes everything in it, not only entries. The trigger checked that the mark covered the
entries, but not that the newest hard state had a durable copy outside the deleted segments. Bug 0005's fix
had just moved the hard state after the mark; before it, the hard state came first and was flushed no later
than the mark, which hid this.

## 5. Fix

A batch that contains a mark is tracked by its *last* record: older segments are deleted only once the whole
batch, hard state included, is durable. That no longer depends on the order of records within the batch.
Seed 8020 passes, as do 10,000 seeds.

## 6. Lesson

Before deleting a container, list everything in it, not just what the deletion is about. And when a fix
reorders writes, ask what relied on the old order.
