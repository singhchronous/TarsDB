# 0032. How a compaction is picked, and where its outputs are cut

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 6.7

## Context

Design 6.7 gives the score (level 0: files over the trigger; deeper levels: bytes over the target), says the highest score at or above 1 wins, and says files are picked "in rotating key order". It does not say how ties are broken, where the rotation is remembered, what happens at the last level, or where an output file may be cut.

## Decision

- Ties go to the shallower level: its files are the ones reads check first.
- The last level is never compacted: there is nowhere below it to go.
- Level 0 takes its oldest file plus every level-0 file that overlaps the growing range, repeated until nothing more overlaps, so no newer version of a key is left above an older one.
- Deeper levels take one file: the first whose smallest key is past where the last compaction of that level ended, wrapping to the first file. That position is kept in memory only. After a restart the rotation starts again at the first file.
- A compaction with one input and nothing overlapping in the next level is a trivial move: one manifest edit, no data rewritten.
- Output files are cut when they reach the target size, but only between two user keys, so every version of a key stays in one file and files in levels 1 and deeper never overlap. `Version.apply` refuses an edit that would make them overlap.

## Alternatives rejected

Saving the rotation position in the manifest, as LevelDB does: an extra edit field and more recovery code. Losing it costs only some fairness right after a restart.

## Consequences

`CompactionPicker` holds the policy and `CompactionJob` does the work, so the policy can be tested without disks. The engine simulator draws small level sizes so that data reaches level 4 and deeper in its runs.
