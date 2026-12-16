# 0034. One background job at a time, flush first; back-pressure as a signal

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 5.7, 6.9, 6.11

## Context

Design 6.11 says the engine tells the node to delay writes at the level-0 slowdown threshold and to stop at the stop threshold or with more than two frozen memtables. It does not say how long a delay is, or whether a flush and a compaction may run at once. ADR 0028 already gave the manifest to one job at a time.

## Decision

- At most one background job runs: a flush or a compaction. When one finishes, a waiting flush goes first, because frozen memtables hold memory and stop writes sooner than level 0 does.
- Deleting replaced files is a separate task, so a slow delete never holds up the next flush.
- The engine never refuses a write. It reports a `WriteStall` level (none, slowdown, stop), and tells its listener when the level changes. The caller holds writes back: at slowdown each write waits 1 ms (`WriteStall.SLOWDOWN_DELAY_MICROS`) once; at stop, writes wait until the level drops.

## Alternatives rejected

Flush and compaction in parallel, as LevelDB and RocksDB do: two jobs would edit the manifest and allocate file numbers concurrently, and the simulator would have far more orderings to explore. One job is enough until benchmarks show compaction falling behind.

## Consequences

The real runtime needs three worker threads: one for the log flush, one for the job, one for deletions. The simulator checks that writes never stop for good and that the engine never goes quiet with work still due.
