# 0056. Milestone 9 in two parts, and what the Mac's fsync really does

- **Status:** accepted
- **Date:** 2026-12-21
- **Design section:** 15.1, 15.7, 17.1

## Context

Milestone 9 ends with a results page and at least three tuning write-ups (design 17.1), and results must come
from native Linux with fsync on (design 15.1, ADR 0035). The machine at hand is a Mac. ADR 0035 said Java's
`force` on macOS does not wait for the disk. That was assumed, not measured.

## Decision

- **9a, on the Mac:** the metrics and dashboard, the open-loop generator and both benchmark commands, etcd
  through jetcd, profiling with async-profiler, and the three tuning experiments drafted and measured as
  far as a laptop allows. Every report from it is labelled "not a result" (engine) or "not comparable"
  (cluster).
- **9b, on native Linux** (a laptop booted into Linux, or a cloud machine with local NVMe): the published
  results page, the etcd and RocksDB comparisons, and the final before-and-after numbers of the tuning
  write-ups.
- **The measurement that corrects ADR 0035.** On this Mac (Java 25), `FileChannel.force(false)` after a 4 KiB
  write takes 3.9 ms at p50 and 5.2 ms at p99, which is a real flush. Inside Docker Desktop's Linux VM on
  the same Mac it takes 0.14 ms at p50: the VM acknowledges before the disk has the data. So it is the
  Docker cluster, not native macOS, whose fsync is not trustworthy. The rule stays the same: results come
  only from native Linux. The labels now give the measured reason.

## Consequences

- Latency curves from the Docker cluster on the Mac understate write latency. Their shape (where queues
  start to grow, how failover behaves) is still useful for 9a.
- Nodes sharing one disk slow each other's flushes: on this Mac, three processes forcing at once take
  10.75 ms each against 3.9 ms alone, because each full flush drains the one drive (ADR 0057). 9b gives each
  node its own disk, or its own machine, or the results measure that contention instead.
- A native three-process cluster on the Mac pays a real flush (about 7.75 ms a flush under load, about 6.6
  records each). It is the better place to profile fsync-bound paths before 9b.
