# 0029. Scans see the engine as of the moment they begin

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 6.1, 6.7

## Context

Design 6.1 gives the engine an ordered scan, `iterator()`, but does not say what a scan sees if writes arrive while it is open.

## Decision

A scan records the last sequence number when it is created and ignores every version newer than it. Memtables are walked by repeated "first entry after this key" lookups instead of Java iterators, so writes to the active memtable never invalidate an open scan. The scan merges every memtable and SSTable with a k-way merge, then shows, for each key, the newest version no newer than its sequence number, skipping keys whose version is a tombstone.

## Alternatives rejected

Invalidate a scan on the next write: less code, but a trap for every later user, and snapshot transfer (milestone 7) needs a stable view anyway.

## Consequences

A scan may be kept across writes and flushes. Each step in a memtable costs O(log n) instead of O(1). Milestone 3's compaction deletes SSTables, so it must keep alive the files an open scan reads.
