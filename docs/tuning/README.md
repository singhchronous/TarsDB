# Tuning experiments

Design 15.5: each experiment changes one thing, is measured before and after, and is written up whether or
not it helped. Design 15.6: each write-up has a before-and-after flame graph. The decisions are in
[ADR 0057](../adr/0057-tuning-experiments.md).

**macOS, not comparable.** These runs come from one MacBook Air (Apple M5, 10 cores, Java 25), three nodes
as processes sharing its single SSD. They show what each change does, not what the system can do: milestone
9b repeats them on native Linux with a disk per node (ADR 0056).

| # | Experiment | Kept? | What changed, per request served |
|---|---|---|---|
| 0 | [Pipelined AppendEntries](0-pipelined-append-entries.md) | yes | leader allocation 2.8 MB → 7.4 KB; leader processor time 640 → 185 µs; bytes sent 332 KB → 173 B |
| 1 | [Encode each message once, at its exact size](1-encode-once.md) | yes | leader allocation 7.4 → 6.2 KB (−16%); nothing else measurable |
| 2 | [ZGC against G1](2-zgc-against-g1.md) | no, G1 stays | pauses 11 ms → under 1 ms, too rare on the Mac to move p99.9; on the cloud machines write p99.9 34 → 11 ms at 2,000/s; +13% processor time, 3× heap |
| 3 | [Bloom filter at 6, 10 and 14 bits per key](3-bloom-bits.md) | 10 stays | measured false-positive rate matches the formula; 6 → 10 bits is +15% missing-key reads, 10 → 14 nothing |
| 4 | [Preallocated log segments](4-preallocated-log.md) (cloud machines, ADR 0060) | yes | disk writes per fsync 3.00 → 1.01; write p99 at 2,000/s 28 → 5–6 ms; leader fsync ceiling 1,340/s → none below the disk's 4,000 |

## Method

Cluster experiments (`tools/tuning-run.py`):

1. `deploy/native-cluster.sh start [JVM flags]`: three nodes as plain processes, real fsync, no VM.
2. A 10 s warm-up run, discarded.
3. Every node's `/metrics` read; 25 s of open-loop load (`tars-bench cluster`) at 1,500 requests a second,
   half reads (ReadIndex) and half writes, 5,000 keys, 100-byte values; `/metrics` read again.
4. Per request served: bytes allocated (`tars_jvm_allocated_bytes_total`), processor time
   (`tars_process_cpu_seconds_total`), frames and bytes the leader sent; collections; flushes. Latency
   percentiles from the generator, in ms, timed from when each request was due.
5. Three runs per setting; tables give the mean. A separate pass afterwards attaches async-profiler 4.6 to
   the leader for 10 s of CPU and 10 s of allocation samples. Attaching pauses the node (p99 rose to 423 ms
   in one run), so that pass never counts towards latency.

`tools/flame-top.py FILE` prints a flame graph's heaviest frames as text. Flame graphs are in
[flames/](flames/); open them in a browser.

## What the Mac's disk does to every latency here

Writes wait for the leader's fsync (and one follower's). Alone, a 4 KiB `force` takes 3.9 ms at p50 on this
Mac; with three processes doing it at once, 10.75 ms each, because each full flush drains the one drive's
cache for all of them. Write latency in these runs is about 1.5 flushes (half a flush waiting for the one in
progress, then its own), so it is set by the shared disk, and none of the experiments below could move it.
