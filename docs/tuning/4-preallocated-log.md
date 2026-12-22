# 4. Preallocated log segments

**Hypothesis** (ADR 0059, 0060): on the benchmark machines the write tail comes from the disk's cap of 4,000
operations a second, reached at 1,333 fsyncs because each fsync of a growing log file costs three disk writes.
Writing records over zeros written earlier should make each fsync cheaper and lift that ceiling.
**Answer:** yes. Each fsync went from 3.00 disk writes to 1.01, the fsync ceiling disappeared, and write p99 at
2,000 writes a second fell from 28 ms to 5–6 ms.

## The change

The Raft log keeps its current segment filled with zeros 64 KiB ahead of its records and writes each record
in place (`LogOptions.preallocateBytes`, `raft.preallocateBytes`, default 65536). Older segments are cut to
their records before the next is created; at startup, zeros after the last record are kept. Details and the
recovery rules: [ADR 0060](../adr/0060-preallocated-log-segments.md).

## Method

The cloud machines of ADR 0058 (three 2-vCPU AMD EPYC machines, each node's data on its own local SSD,
generator on node 3, kept a follower), `deploy/azure/bench.sh run prealloc`. For each setting, 0 (off) and
65536 (on), a fresh cluster, then write-only open-loop load at 1,000 to 8,000 writes a second: a 5 s warm-up
and 20 s measured per rate. Around each rate, every node's `/metrics` and its disk's `/proc/diskstats` are
read. Two rounds, off and on in turn, so drift over the half hour shows as a difference between rounds.
`tools/prealloc-analysis.py` makes the table; the raw files are `prealloc-*` in
[docs/results/2026-12-22-azure](../results/2026-12-22-azure/).

## Results

Client write latency in ms, timed from when each write was due; fsyncs and disk writes on the leader. Both
rounds are shown.

| writes/s | zeros ahead | p50 | p99 | p99.9 | leader fsyncs/s | disk writes per fsync | fsyncs over 10 ms |
|---:|---|---:|---:|---:|---:|---:|---:|
| 1,000 | off | 1.0, 1.2 | 4.6, 4.5 | 27.9, 18.1 | 969 | 3.00 | 0.02–0.03% |
| 1,000 | 64 KiB | 1.0, 1.0 | 5.2, 5.2 | 19.8, 15.4 | 970 | 1.01 | 0.03–0.04% |
| 2,000 | off | 1.3, 1.5 | 28.0, 28.2 | 34.7, 39.8 | 1,342 | 3.00 | 1.3% |
| 2,000 | 64 KiB | 1.1, 1.1 | 5.8, 5.3 | 40.4, 36.9 | 1,915 | 1.01 | 0.00% |
| 3,000 | off | 1.8, 3.4 | 33.9, 35.9 | 55.3, 72.9 | 1,345 | 3.00 | 1.4% |
| 3,000 | 64 KiB | 1.0, 1.0 | 5.9, 5.5 | 58.2, 11.2 | 2,820 | 1.01 | 0.00% |
| 4,000 | off | 1.8, 3.0 | 30.6, 34.4 | 34.4, 57.5 | 1,338 | 3.00 | 1.3% |
| 4,000 | 64 KiB | 1.2, 1.1 | 9.3, 10.8 | 15.3, 46.1 | 3,480 | 1.01 | 0.04–0.05% |
| 6,000 | off | 2.0, 2.4 | 31.4, 29.9 | 64.0, 37.3 | 1,334 | 3.01 | 1.2% |
| 6,000 | 64 KiB | 1.4, 1.4 | 19.9, 19.4 | 60.8, 35.4 | 3,770 | 1.01 | 0.07–0.08% |
| 8,000 | off | 2.1, 2.8 | 28.6, 30.8 | 41.3, 76.7 | 1,329 | 3.01 | 1.0% |
| 8,000 | 64 KiB | 1.5, 1.4 | 17.5, 18.7 | 38.6, 36.0 | 3,640 | 1.01 | 0.07% |

No write timed out or failed in any run.

- **Disk writes per fsync: 3.00 → 1.01**, the same at every rate. ADR 0059's local test counted 2 with the
  file written in advance; this disk counts one.
- **The fsync ceiling is gone.** Off, the leader never passed about 1,340 fsyncs a second whatever the load,
  and 1–1.4% of them took over 10 ms. On, fsyncs follow the load to about 3,800 a second, near the disk's cap
  of 4,000, and fsyncs over 10 ms are rare. Above that, group commit puts more writes in each fsync.
- **p99 falls 5× at 2,000 and 3,000 writes a second** (28–36 ms → 5–6 ms) and about 3× at 4,000. At 6,000
  and 8,000 it is 18–20 ms: the disk's cap is near again, and then fsyncs queue.
- **p99.9 hardly moves, and its two rounds often disagree** (3,000 on: 58 ms and 11 ms). That last 0.1% is
  something else. ADR 0059 found young-generation GC pauses of 33–100 ms on the nodes at these rates, which
  is the first suspect, but these runs did not test it.
- At 1,000 writes a second nothing changes: the disk was far from its cap.

**Kept:** 64 KiB of zeros ahead, on by default.

## Flame graphs

None for this experiment. The time it removes is time the leader spent waiting for the disk inside fsync,
not processor time, and a CPU or allocation flame graph does not show it. The disk counters above are the
before-and-after evidence instead.
