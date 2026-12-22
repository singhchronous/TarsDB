# Postmortem 2. Write p99 jumped from 5 to 28 ms on the benchmark machines

- **Date:** 2026-12-22, milestone 9
- **Impact:** the first published results showed TarsDB's write p99 at 27–33 ms from 2,000 writes a second,
  against etcd's 6–11 ms on the same machines. Nothing was lost; every write was still durable and
  linearizable. It was slow, and a database whose p99 jumps sixfold at a quarter of its throughput has a
  problem worth finding.
- **Records:** [ADR 0059](../adr/0059-write-tail-investigation.md) (the investigation),
  [ADR 0060](../adr/0060-preallocated-log-segments.md) (the fix),
  [tuning write-up 4](../tuning/4-preallocated-log.md) (before and after)

## What happened

On three Azure machines, each with its own local SSD, TarsDB's write latency was as good as etcd's up to
1,000 writes a second (p99 4.9 ms), then its p99 jumped to 27–33 ms and stayed there at every higher rate.
The median hardly moved. On the development Mac no such jump had been seen, because the Mac's shared disk made
every write slow.

## Timeline

1. **First run** (`eb63479`). The results page shows the jump; the summary calls it TarsDB's weakness.
2. **First suspects ruled out.** Garbage collection and memtable flushes: with every slow write logged with its
   wall-clock time and lined up against GC logs and sampled counters, 3% of 5,643 slow writes at 2,000 a second
   overlap either. Not the client either: the leader's own request histogram shows the same tail.
3. **The clue.** Each node's log fsync rate grows with load to 960 a second at 1,000 writes a second, then stops
   at 1,333, at both 2,000 and 4,000. A rate that stops growing while the load grows is a ceiling.
4. **The ceiling.** Azure caps these machines' local disk at 4,000 operations a second
   (`CombinedTempDiskAndCachedIOPS`), and 1,333 × 3 = 4,000. Counting on ext4 confirms it: 2,000 appends to a
   growing file, each followed by `fdatasync`, cost 6,002 disk writes, three per fsync. The same appends into
   a file already written to full size cost two.
5. **Fix** (`60a1377`). Log segments are filled with zeros ahead of the records, so an append no longer changes
   the file's length and ext4 has no length change to journal. Measured: 1.01 disk writes per fsync, and write
   p99 at 2,000 a second 28 → 5–6 ms, at 4,000 31–34 → 9–11 ms.
6. **Re-run** (`c086c54`). Every table measured again: write p99 4.5 ms at 2,000 a second, 9.8 ms at 4,000.

## Root cause

An append-only log grows its file on every append. `fdatasync` must make a changed file length durable,
because without it the appended data cannot be found after a crash; ext4 does that through its journal, which
costs two more disk writes. The design (7.6) chose `force(false)` knowing it flushes "the data and, when it
changed, the file length", and in an append-only log the length always changes. On a disk with an operation
cap, three writes per fsync brought the cap three times closer.

## What detected it

The comparison with etcd on the same machines. Alone, a 28 ms p99 might have looked like what a cloud disk
does. Next to etcd's 6–11 ms on the same disk, it was a TarsDB problem. etcd preallocates its log segments;
its own disk writes were not counted, but that is a likely reason its tail rises later.

## What changed

- Log segments are preallocated, 64 KiB ahead of the records (ADR 0060). Recovery treats zeros after the last
  record as unused space, and was tested by crashing at every disk operation.
- The tools that found it stay in the benchmark scripts: slow writes logged with wall-clock times, GC logs,
  counters sampled every half second, and `tools/tail-analysis.py` to line them up. The next tail starts
  with them.
- One leftover tail was then found the same way: the slowest 0.1% of writes are G1's young-generation pauses
  (ZGC cuts write p99.9 from 34 to 11 ms; [results](../results/README.md)).
