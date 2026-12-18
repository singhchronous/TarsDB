# 0049. Log truncation by segment boundaries, and invariants with a snapshot

- **Status:** accepted
- **Date:** 2026-12-18
- **Design section:** 7.8, 10.2, 13.1

## Context

Design 10.2 deletes a log segment once every entry in it is flushed into the engine, committed, and older
than the retention window, after a flushed SNAPSHOT_MARK. A segment, though, holds whatever was appended
while it was open: entries, hard states and marks, mixed. Entries are also overwritten by appending (ADR
0009), so a segment's highest index is not its last. The design does not say how to decide that a whole
segment is safe to delete, nor how replay reads a log whose start is gone. And the invariant checks of ADR
0043 compare logs by a hash of everything from index 1, which a node that forgot its start cannot compute.

## Decision

- **Compaction point.** On each tick the node computes S = min(engine flushed index, commit index, last index −
  `raft.logRetention`). When S is at least a quarter of the window past the last mark (at least 1), the core
  takes `Compact(S)`: it forgets entries up to S, keeps S's term, and emits a SNAPSHOT_MARK(S, term) and its
  hard state.
- **Boundaries.** Before a mark is appended the log starts a new segment k, and the node records L_k, the
  highest entry index appended so far. Every segment below k holds only entries at or below L_k. When a mark
  at S becomes durable, the node deletes every segment below the newest boundary k with L_k ≤ S. "Durable"
  means the mark's whole batch, the hard state written after it included: deleted segments take their hard
  states with them, so a newer one must already be safe in segment k (docs/bugs/0006).
- **Replay.** A log may now start with a mark at S₁ and have the entries after it up to some L missing, because
  they were in deleted segments; a later mark at S₂ ≥ L is what allowed the deletion. Replay therefore accepts
  a gap after a mark, keeps the entries after it, and requires at the end that the entries start right after
  the final snapshot point. A log that starts after index 1 with no mark is refused, as before. At a mark
  whose index lies in such a gap the term there is unknown, and the entries after it are kept: if the node
  had dropped them for a snapshot of another history, the entries it appended next replace them (ADR 0009),
  or a later mark does.
- **Opening.** The node opens the log from its oldest segment on disk; deletions run oldest first, so a
  missing segment in the middle is still damage.
- **Invariants.** The core keeps, for its entries after the snapshot, a running sum of per-entry hashes
  (`RaftCore.entryHash(index, term)`). A sum, unlike a chained hash, gives the hash of any range from two
  prefix values, so a node can report the hash of its log from its snapshot to any index. The checker keeps
  the hash of every committed entry, so it can compare a node's log with what was committed over whatever
  range the node still holds. A node whose snapshot passes anything ever committed is a state machine safety
  violation.

## Alternatives rejected

- **Rewriting the surviving entries into a fresh segment.** It copies up to a whole retention window per
  truncation, and adds a crash window of its own.
- **Deleting by each segment's highest index.** Wrong after an overwrite: a segment can hold a high index
  that a later append replaced with a lower one.

## Consequences

Truncation never reads a segment; it costs one new segment per mark. The design's record table gains no
new record type. **Changes** ADR 0043: logs are compared by additive hashes over the range a node holds.
