# 2. ZGC against G1

**Hypothesis** (design 15.5): ZGC gives shorter pauses and a lower p99.9, possibly at lower throughput.
**Answer here:** shorter pauses, yes; a lower p99.9, no; more processor time and memory, yes.

## The change

`-XX:+UseZGC` on every node (generational, the only ZGC in Java 25), against the default G1. Nothing else.

## Results (mean of 3 runs each)

| per 25 s run, all three nodes | G1 | ZGC |
|---|---|---|
| collections | 4 young, about 11 ms each | 5 pauses under 1 ms each, 1 concurrent cycle |
| processor time per request | 333 µs | 378 µs (+13%) |
| heap in use at the end, per node | about 95 MB | about 300 MB |

| latency, ms | p50 | p99 | p99.9 | max |
|---|---:|---:|---:|---:|
| writes, G1 | 17.6 | 27.3 | 30.4 | 35.7 |
| writes, ZGC | 18.0 | 28.4 | 32.1 | 36.5 |
| reads, G1 | 15.6 | 28.4 | 32.8 | 36.9 |
| reads, ZGC | 16.1 | 29.3 | 34.1 | 37.8 |

**Why p99.9 did not move.** A pause delays the requests that arrive during it. Four 11 ms pauses in 25 s
across three nodes, at 1,500 requests a second, touch about 66 of 37,500 requests, 0.18%; only the leader's
pauses delay everyone, and those touch well under the 0.1% that p99.9 looks at. After experiment 0 the
nodes allocate about 9 MB a second, so G1 rarely has anything to do.

ZGC's "bytes allocated" reads higher (9.4 KB against 6.4 KB per request) because the counter counts the
thread-local buffers threads take, which ZGC sizes differently; it is not comparable across collectors.
Pause times under 1 ms show as 0 in our histogram's sum, because the JVM reports durations in whole ms.

**Not kept:** G1 stays the default. ZGC is worth revisiting when heaps are large enough for G1's young
pauses to grow, or when allocation is heavy enough for pauses to reach p99.9.

## Repeated on the cloud machines (ADR 0061)

On the benchmark machines of the [results page](../results/README.md), after ADR 0060 removed the disk's
own tail, writes only, a fresh cluster for each collector (`gcmode-*.md`):

| writes/s | G1 p99 / p99.9 / max ms | ZGC p99 / p99.9 / max ms |
|---:|---|---|
| 2,000 | 5.5 / 34 / 52 | 5.7 / 11 / 25 |
| 4,000 | 12 / 67 / 85 | 7.8 / 20 / 26 |

There ZGC does lower p99.9, by about two thirds. The Mac's latency was set by its shared disk, which hid the
pauses; on these machines writes take about 2 ms, the load is higher, and the leader's young pauses (up to 70 ms in its GC log
during the G1 runs, `gc-node1-8594.log`) now reach the slowest 0.1%. G1 still stays the default, for the processor time and
memory measured above, and the results page recommends ZGC where p99.9 matters most.

## Flame graphs

G1: experiment 1's [CPU](flames/1-encoded-once-cpu.html) and [allocation](flames/1-encoded-once-alloc.html)
(same code, default collector). ZGC: [CPU](flames/2-zgc-cpu.html), [allocation](flames/2-zgc-alloc.html).
ZGC's work shows up inside the application's own frames: its load barriers (`ZBarrierSet`) and object
relocation (`ZRelocate`), each about half a percent of samples, where G1's barriers are a fraction of that.
