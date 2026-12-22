# 0059. The write tail on the benchmark machines: three disk writes per fsync against a 4,000 IOPS cap

- **Status:** accepted
- **Date:** 2026-12-22
- **Design section:** 7.6, 15.4, 15.6

## Context

The first results on the benchmark machines (ADR 0058) showed TarsDB's write p99 jump from 4.9 ms at 1,000
writes a second to 27–33 ms from 2,000 on, while etcd's stayed at 6–11 ms up to 4,000. A p99 says how many
writes were slow, not when, so it cannot tell a garbage-collection pause from a memtable flush from the disk.

## Decision

Measure when, not only how many:

- `tars-bench cluster --slow-out FILE` records every operation of 10 ms or more with its due time on the wall
  clock (`OpenLoop.recordSlow`).
- On the benchmark machines every node and the generator write a GC log with wall-clock times, and the
  `tail` suite of `deploy/azure/node.sh` samples each node's flush, compaction, write-stall, log-fsync and GC
  counters every half second and keeps each node's `/metrics` before and after each rate.
- `tools/tail-analysis.py` lines the slow writes up against all of it.

## What it found (2026-12-22, 1,000, 2,000 and 4,000 writes a second)

- Not garbage collection and not memtable flushes: at 2,000 a second, 3% of the 5,643 slow writes overlap
  either. The slow writes are not bursts: about 300 in every second of the run, some 15% of all writes.
- Not the client: the leader's own request histogram has the same tail, and no request was answered "busy".
- The log's fsync rate stops growing: 960 a second on each node at 1,000 writes a second, 1,333 at both 2,000
  and 4,000. At that rate about 1% of fsyncs take 10–25 ms instead of 0.5 ms, on all three nodes, and every
  write queued behind one waits with it.
- Azure gives these machines `CombinedTempDiskAndCachedIOPS = 4000` (`az vm list-skus`), and 1,333 × 3 =
  4,000. Counted on ext4 (`/proc/diskstats`, 2,000 appends of 150 bytes, each followed by `fdatasync`): a
  growing file costs 6,002 disk writes, 3 per fsync, because each append changes the file's length and ext4
  journals that change; the same appends into a file already written to full size cost 4,000, 2 per fsync,
  and take 36 µs each instead of 113 µs.

So the tail is the disk's operation cap, reached early because every append grows the log file (design 7.6:
`force(false)` flushes "the data and, when it changed, the file length", and in an append-only log the length
always changes). etcd preallocates its log segments, which is a likely reason its tail rises later; its own
disk writes were not counted.

## Consequences

- The results page states the cause. Any fix is a separate decision: it changes the log's file format or its
  group commit, and is measured as a tuning experiment (design 15.5).
- The slow-write log, GC logs and counter sampling stay in the scripts: they cost nothing when not used, and
  the next tail has the same tools.
