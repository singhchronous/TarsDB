# 0023. Replay rules the design table does not spell out

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 7.3, 7.8

## Context

Design 7.8's table covers damaged records. Some situations are not in it: a zero region followed by real data; a last segment whose header never reached the disk; a segment missing from the middle of the sequence.

## Decision

1. A zero-length frame is the end of the log only if every byte after it is zero. Real data after a zero gap means flushed data was lost: corruption.
2. If the last segment is no longer than a header and the header is invalid, the crash hit while the segment was being created. Its header is flushed before any record is written to it (design 7.3), so nothing in it was ever relied on. It is deleted and recreated.
3. A gap in the segment ids is corruption: segments are created in order and only ever deleted from the front.
4. Before a new segment is created, the old one is flushed completely. This is what makes design 7.8's rule fair: any damage in an older segment is corruption, because a crash cannot tear it.
5. After truncating a torn tail, the new length is flushed before anything is appended.

## Alternatives rejected

Treat any zero-length frame as the end, as the table reads: would silently drop flushed records that follow a zeroed sector. Refuse to start on a half-created last segment: a crash at the wrong instant would make a healthy node unable to start.

## Consequences

Rule 1 is stricter than the design's table; a file system that writes later pages before earlier ones and leaves zero holes inside unflushed data would make a node refuse to start. The simulated disk does not model such holes (ADR 0025). If milestone 8's real-process tests show them, this rule must be revisited.
