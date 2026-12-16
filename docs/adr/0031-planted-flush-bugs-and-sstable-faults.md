# 0031. Flush bugs B11 and B12 are planted now; the simulator damages SSTables too

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 12.8, 13.5, 17.1

## Context

Design 17.1 asks for B10 to B12 to be detected by the end of milestone 3. B11 (directory not flushed after creating an SSTable) and B12 (manifest updated before the SSTable is flushed) break the flush, which is written in milestone 2. Milestone 1's simulator only flipped bits in older log segments, and treated any engine failure as an injected fsync fault.

## Decision

B11 and B12 are wired into the flush now, behind switches that are off by default, and the simulator test requires each to be caught. B10 (compaction drops a tombstone) waits for milestone 3. The simulator also flips bits in SSTables. If the damaged file is still in use after the restart, the engine must refuse to start, or fail the full scan that the recovery check always runs. Recovery deletes obsolete log segments and orphan SSTables without reading them, so damage to those files needs no detection. An engine failure is accepted only if the simulated disk actually injected an fsync failure. Memtables are tiny in 70% of seeds, so flushes overlap crashes, and large in the rest, so crashes still tear log writes.

## Alternatives rejected

Planting B11 and B12 in milestone 3: the flush would ship untested against the very mistakes the ordering rule exists to prevent.

## Consequences

The simulator test reports crashes that cut a flush short, which is milestone 2's exit condition, and requires more than 500 of them. Accepting a failure only after an injected fault caught a real bug (docs/bugs/0001).
