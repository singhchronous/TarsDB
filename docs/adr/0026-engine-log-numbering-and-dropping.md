# 0026. Engine log segments keep their own numbers; flushed segments are dropped from the front

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 6.4, 6.8, 6.10, 6.12

## Context

Once a memtable is in an SSTable, the log segments holding its writes are obsolete. The manifest records a "log number" (design 6.8): segments below it are obsolete. The design's example file names (`000012.sst`, `000013.wal`) suggest SSTables and log segments share one counter. But the log from milestone 1 numbers its segments 1, 2, 3 with no gaps, and treats a gap as a lost segment: a check that only works if the log owns its numbers.

## Decision

SSTables and manifests share the manifest's "next file number"; log segments keep their own consecutive numbers. When a memtable is frozen, the log starts a new segment and returns its number, so every write in that memtable lies in lower-numbered segments. After the flush is recorded in the manifest, that number becomes the log number, and the log deletes lower segments oldest first, flushing the directory after each. `DurableLog.open` takes the first needed segment: it deletes any lower segment left by a crash without reading it, requires the remaining segments to start exactly there with no gap, and, if none remain, numbers the next segment from there, never lower. Replay accepts only writes newer than the flushed sequence; an older one in a needed segment is corruption.

## Alternatives rejected

One shared counter: matches the design's example, but loses the gap check, so a lost log segment would go unnoticed. Deciding per record, by sequence number alone, which old records to skip: works for replay but never frees disk space.

## Consequences

A `.wal` and an `.sst` may carry the same number; the suffix tells them apart. Writing the first test for "every segment dropped" exposed a bug where the log appended to a segment that no longer existed (docs/bugs/0001). Under Raft (milestone 5) the engine log is off, and the Raft log's own segments are named by first entry index, as noted for milestone 5.
