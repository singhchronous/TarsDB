# 0045. ReadIndex is built in milestone 5

- **Status:** accepted
- **Date:** 2026-12-17
- **Design section:** 9.3, 17.1

## Context

Design 17.1 puts reads in milestone 6. Milestone 5 must check a full workload for linearizability, and a workload with no safe reads checks little: most stale-state bugs show only through a read.

## Decision

- ReadIndex (design 9.3) is built now. A leader first commits an entry of its own term. It notes its commit index as the read index, and confirms its leadership with a round of heartbeats. A read is answered once a majority has echoed that round and the node has applied up to the read index.
- One round is in flight at a time; reads arriving meanwhile share the next.
- A leader that steps down drops its waiting reads, and the clients hear `NotLeader`.
- Lease reads, unsafe local reads and the read bugs B6 to B8 stay in milestone 6.

This also replaces ADR 0036's rule that a follower refuses any `AppendEntries` with entries: replication is now built.

## Alternatives rejected

Reads through the log: correct, but every read would cost a disk write. That would also hide the read path that milestone 6 tests.

## Consequences

Milestone 6 adds the other read modes and their planted bugs on top of a read path already checked by milestone 5's simulator.
