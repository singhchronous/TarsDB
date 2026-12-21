# 0. Pipelined AppendEntries

**Question** (design 15.5): does pipelining AppendEntries raise throughput? **Answer here:** it removes a
resend storm that was costing 99.7% of the leader's allocation and 70% of its processor time.

## What the profile found

The first profile (ADR 0055) showed 86% of the leader's allocated bytes were `byte[]` from encoding
messages to followers. Counting frames showed why: for each request served, the leader sent **249 frames
and 332 KB**, for about 150 bytes of data.

The leader advanced a follower's next index only when the follower acknowledged. So:

1. Each proposal sent every follower *all* entries it had not yet acknowledged. A follower acknowledges
   after its fsync, about 10 ms later, by which time about 8 more writes have been proposed (half of 1,500
   requests a second are writes).
2. Each reply that left a follower behind triggered another send of everything still unacknowledged, which
   drew another reply. Every proposal started such a chain; the chains ran until the follower caught up.

Nothing was unsafe: commit counts only acknowledged entries. It was waste.

## The change

After sending entries, the leader moves the follower's next index past them (`RaftCore.sendAppend`). A
success never moves it back; a rejection moves it back as before. The next index is only a guess at where
to send from; the follower's log-matching check (design 8.5) catches a wrong guess. A lost message is
repaired by the next one, which arrives with a gap and is rejected; with nothing new to send, the heartbeat
does it.

Checked by: every Raft unit test (one now expects one extra AppendEntries, the probe that discovers a
follower needs a snapshot); 2,000 simulator seeds with faults; every planted bug still caught. B7 moved:
12,000 seeds caught it 6 times before and 3 after (first at seed 8256), so its test now searches 10,000
seeds instead of 3,000. The simulator itself runs 37% faster (12,000 seeds in 201 s instead of 320 s),
because the storm happened inside it too.

## Results (mean of 3–4 runs)

| per request served | before | after |
|---|---:|---:|
| frames sent by the leader | 249 | 1.2 |
| bytes sent by the leader | 332 KB | 173 B |
| bytes allocated, leader | 2.8 MB | 7.4 KB |
| bytes allocated, all three nodes | 4.3 MB | 12.7 KB |
| processor time, leader | 640 µs | 185 µs |
| processor time, all three nodes | 1,259 µs | 330 µs |
| garbage collections in 25 s, all nodes | 714 | 4 |

| latency, ms | p50 | p99 | p99.9 | max |
|---|---:|---:|---:|---:|
| writes before | 13.4 | 21.0 | 34.1 | 39.7 |
| writes after | 18.5 | 29.2 | 31.6 | 35.1 |
| reads before | 16.6 | 29.4 | 40.9 | 47.3 |
| reads after | 15.3 | 27.1 | 31.5 | 37.7 |

**Writes got slower at p50 and p99, and here is why.** The leader's average flush rose from 7.75 ms to
11.2 ms, and write latency is about 1.5 flushes. Three processes flushing one SSD at once take 10.75 ms
each (measured, see the [README](README.md)). Before, the storm kept the nodes so busy that they started
flushes less often; with it gone, the disk is the bottleneck, as it should be. On machines with a disk
each, this cost goes away; 9b measures that. The tail (p99.9, max) and all read percentiles improved.

## Flame graphs

- Before: [CPU](flames/0-storm-cpu.html), [allocation](flames/0-storm-alloc.html) (20 s each). The leader's
  event loop spends its time in `RaftNode.send` → `MessageCodec.encode` and `Frames.message`.
- After: [CPU](flames/0-pipelined-cpu.html), [allocation](flames/0-pipelined-alloc.html) (10 s each). The
  CPU graph is mostly threads waiting (`__psynch_cvwait`, `kevent`): the leader waits on the disk.

CPU samples per second fell from 115 to 48; allocation samples, which async-profiler takes per fixed amount
allocated, from about 9,500 to 26 per second, the same 360-fold drop the counters show.
