# 0037. Raft record layout; a node sends a promise only after everything before it is durable

- **Status:** accepted
- **Date:** 2026-12-17
- **Design section:** 5.6, 7.2

## Context

Design 7.2 lists the fields of `ENTRY` (term, index, command type, command bytes) and `HARD_STATE` (term, voted-for, commit index) but not their encoding. Design 5.6 says messages in `sendAfterSync` wait for "that fsync", but a repeated vote grant adds no record and still depends on the earlier one.

## Decision

- `ENTRY`: term (8 bytes), index (8 bytes), then the command. The command's first byte will be its type once the state machine defines commands (milestone 5); an empty command is a leader's no-op.
- `HARD_STATE`: term (8 bytes), voted-for (4 bytes, 0 for no one), commit index (8 bytes). Integers little-endian (ADR 0017). Record type numbers: `ENTRY` 1, `HARD_STATE` 2, `SNAPSHOT_MARK` 3.
- Replay keeps the last `HARD_STATE` and applies `ENTRY` records with the suffix rule of ADR 0009. A gap, a term that goes back, or an unknown type is corruption.
- `RaftNode` sends a `sendAfterSync` message only once every record appended so far is durable, not just the records of its own `Ready`.
- The Raft log lives in the node's `raft/` directory as `.log` segments. If it fails, the node stops (design 7.7).

## Alternatives rejected

Waiting only for the `Ready`'s own records: a duplicate `RequestVote` would be answered before the first grant's vote is on disk.

## Consequences

`RaftNode.durableHardState()` reports what the disk holds, from the log's own durability callbacks; the simulator checks every vote grant against it.
