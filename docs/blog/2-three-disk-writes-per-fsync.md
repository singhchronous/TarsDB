# Three disk writes per fsync

*Why a database's write latency jumped sixfold on cloud machines, and how counting disk operations traced
it to a file's length.*

TarsDB is a Raft-replicated key-value database I built from scratch. A write is acknowledged only once a
majority of its three nodes has it on disk, which means every write waits for an **fsync**: the system call
that returns only when data has reached stable storage. Durable writes are as fast as fsync, so I expected
fsync to set the latency. I did not expect what the first cloud benchmark showed.

## The symptom

I ran TarsDB and etcd, a production Raft database, on the same three Azure machines (2 vCPUs each, each with
its own local SSD), with an open-loop load generator: requests sent at a fixed rate whatever happens to
earlier ones, each timed from when it was due, so a stall shows up in the tail instead of quietly lowering
the load.

| writes/s | TarsDB p99 | etcd p99 |
|---:|---:|---:|
| 1,000 | 4.9 ms | 5.8 ms |
| 2,000 | 27 ms | 6.3 ms |
| 4,000 | 33 ms | 11 ms |

Up to 1,000 writes a second the two matched. Then TarsDB's p99 (the latency 99% of writes beat) jumped sixfold
and stayed there, while its median barely moved. On my laptop I had never seen this, but there all three nodes
shared one disk, and every write was slow.

## The usual suspects

A p99 says how many writes were slow, not when. So the first step was to record *when*: the load generator
logged every write slower than 10 ms with its wall-clock time; every node wrote a garbage-collection log with
wall-clock times; and a script sampled each node's counters (memtable flushes, compactions, write stalls, log
fsyncs) every half second. Then a small script lined them up.

- **Garbage collection?** Java's collector pauses the process now and then. But only 3% of the 5,643 slow
  writes at 2,000 a second overlapped a pause or a memtable flush.
- **The client?** The leader's own request histogram had the same tail.
- **Bursts?** No: about 300 slow writes in every second of the run, some 15% of all writes. Something was
  slowing writes all the time.

## A rate that stops growing

The counter that gave it away was the log's fsync rate on each node. TarsDB uses **group commit**: while one
fsync runs, new writes queue up and go out together in the next. So fsyncs per second should rise with load
until fsyncs are back to back.

| writes/s | fsyncs per second, each node |
|---:|---:|
| 1,000 | 960 |
| 2,000 | 1,333 |
| 4,000 | 1,333 |

A rate that stops growing while the load doubles is a ceiling. And at 1,333 fsyncs a second, about 1% of fsyncs
took 10–25 ms instead of half a millisecond. Every write queued behind one of those waited with it.

1,333 is an odd number for a ceiling, until you multiply it by three. Azure publishes the limits of each
machine size, and these allow `CombinedTempDiskAndCachedIOPS = 4000`: four thousand disk operations a second on
the local disk. 1,333 × 3 = 4,000. So each fsync was costing three disk operations. Why three?

## Counting

Linux counts every disk operation in `/proc/diskstats`. On one of the machines I wrote 2,000 records of 150
bytes to a file, each followed by `fdatasync`, and counted:

| file | disk writes | per fsync | time per append |
|---|---:|---:|---:|
| growing with each append | 6,002 | 3 | 113 µs |
| written to full size in advance | 4,000 | 2 | 36 µs |

Here is why. `fdatasync` must flush the data, and also any metadata needed to read that data back. When an
append makes the file longer, the new length is such metadata: without it the appended bytes could not be
found after a crash. ext4 records the length change in its journal, which costs extra writes. An append-only
log grows its file on every single append, so every fsync paid for a length change.

The design document had even said so. It chose `FileChannel.force(false)`, which flushes "the data and, when
it changed, the file length". In an append-only log the length always changes.

etcd avoids this. Its write-ahead log preallocates each segment to full size when it creates it, so appends
write into space the file already has. I didn't count etcd's disk writes, so I can't say how much of its
better tail comes from that. But it was the obvious difference.

## The fix: write over zeros

TarsDB's log now keeps zeros 64 KiB ahead of its records and writes each record over them. The file length
changes once per 64 KiB, not once per append, so a typical fsync has no length to record. Two details made it
safe:

- **Recovery must tell unused space from damage.** After a crash, the end of the last segment is zeros. A
  record's checksum would catch any garbage, but zeros are a normal state now, not a torn write, so recovery
  treats a run of zeros after the last valid record as free space and keeps it.
- **Older segments are cut back to their records** before the next segment is created, so only the newest
  segment ever has zeros at its end, and a reader never has to guess.

I tested it the way every change to the log is tested: crash the log at every single disk operation of a
sequence of appends, flushes and segment switches, reopen it, and check that every acknowledged record is
there and nothing else is.

## The result

Same machines, same load, two rounds each with preallocation off and on:

| writes/s | p99 off | p99 on | leader fsyncs/s off | on | disk writes per fsync off | on |
|---:|---:|---:|---:|---:|---:|---:|
| 2,000 | 28 ms | 5–6 ms | 1,342 | 1,915 | 3.00 | 1.01 |
| 4,000 | 31–34 ms | 9–11 ms | 1,338 | 3,480 | 3.00 | 1.01 |
| 8,000 | 29–31 ms | 18–19 ms | 1,329 | 3,640 | 3.01 | 1.01 |

One disk write per fsync instead of three, and the fsync ceiling gone: the leader now follows the load up to
the disk's real limit. In the final benchmark run TarsDB's write p99 was 4.5 ms at 2,000 writes a second
against etcd's 7.1, and 17 ms at 8,000 against etcd's 56.

## The last 0.1%

The slowest 0.1% of writes didn't improve: 15–60 ms. With the disk out of the way, garbage collection was
the suspect again, so I ran the same writes with ZGC, a collector whose pauses stay under a millisecond:

| writes/s | p99.9, G1 | p99.9, ZGC |
|---:|---:|---:|
| 2,000 | 34 ms | 11 ms |
| 4,000 | 67 ms | 20 ms |

That tail was G1's young-generation pauses, which reached 70 ms in the leader's log. G1 is still the default:
ZGC cost 13% more processor time and three times the heap when I measured it earlier. But where the slowest
writes matter more than processor time, it's one flag.

## What I took from it

- **A tail needs a timestamp.** Percentiles tell you that something is slow. Lining slow requests up against
  everything else that happened at the same moment tells you what.
- **Look for the rate that stops growing.** Under rising load, the first counter to go flat is the bottleneck.
- **Multiply.** A ceiling that isn't a round number is often a round number divided by a cost per operation.
- **Compare on the same hardware.** On its own, a 28 ms p99 on a cloud disk looks plausible. Next to etcd's
  6 ms on the same disk, it was clearly TarsDB's problem.

The investigation, its scripts and raw data are in the repository: [ADR 0059](../adr/0059-write-tail-investigation.md),
the fix in [ADR 0060](../adr/0060-preallocated-log-segments.md), and every number above in
[the results](../results/README.md).
