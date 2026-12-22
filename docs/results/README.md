# TarsDB benchmark results

The results page of design 15.7: the test machines, one table per benchmark family, latency against offered
load for the three-node cluster, the failover distribution, and the tuning write-ups. Every number here is
copied from a report in [`2026-12-22-azure/`](2026-12-22-azure/), which records the exact command, Java
version, flags and data size beside it (design 15.1).

## Summary

- **Three-node cluster, every write on disk on a majority before it is acknowledged.** Up to 8,000 writes a
  second TarsDB's median stays at 1.2–3.3 ms, as low as or lower than etcd's on the same machines; at 16,000
  a second both are saturated.
- **TarsDB's write tail was its weakness, and is now fixed:** in the tables below, from 2,000 writes a second
  its p99 sits at 27–33 ms, where etcd's is 6–11 ms up to 4,000. The cause was the disk's cap of 4,000
  operations a second, reached at 1,333 fsyncs because each append that grew the log cost three disk writes
  ([ADR 0059](../adr/0059-write-tail-investigation.md)). With log segments filled with zeros in advance
  ([ADR 0060](../adr/0060-preallocated-log-segments.md)) an fsync costs one disk write, and write p99 is
  5–6 ms at 2,000 and 3,000 writes a second, 9–11 ms at 4,000 ([tuning write-up 4](../tuning/4-preallocated-log.md)).
  The tables below were measured before that change and have not been re-run.
- **Reads hold up further.** At 16,000 linearizable reads a second TarsDB answers at a 2.6 ms median and
  23 ms p99; etcd is past saturation there, with a third of its reads timing out.
- **Failover:** a median of 1.6 s and a maximum of 2.9 s from killing the leader to the first successful
  write on the new one, over 20 trials.
- **Storage engine against RocksDB, one machine:** the same write throughput, about 11,500 synchronous writes
  a second; RocksDB reads existing keys about twice as fast and missing keys three times as fast, because
  TarsDB examines 2.8 files per read where RocksDB examines about one block.

## Test machines

Three machines in Azure's indiasouthcentral region on 2026-12-22 ([ADR 0058](../adr/0058-benchmark-machines.md)):

| | nodes 1 and 2 | node 3 |
|---|---|---|
| size | Standard_D2as_v4 | Standard_E2as_v4 |
| processor | AMD EPYC 7763, 2 vCPUs | the same |
| memory | 8 GB | 16 GB (the node's heap is 2 GB on every machine) |
| data disk | its own local SSD, 16 GB, ext4 | its own local SSD, 32 GB, ext4 |
| one fsync of 4 KiB (`dd oflag=dsync`, 1,000 writes) | 0.71 ms | 0.69 ms |

Ubuntu 24.04 (kernel 7.0.0-1020-azure), Temurin 25.0.5.1, etcd v3.7.5, RocksDB 11.14.0 through its Java
binding. The machine descriptions are in `machine-node1.txt` to `machine-node3.txt`.

**The load generator runs on node 3**, because the subscription allows six vCPUs and the three nodes take
them all. Node 3 is kept a follower: before each sweep, if it leads, it is restarted (TarsDB) or leadership is
moved away (etcd). A write commits once the leader and one follower have it on disk, and nodes 1 and 2 are
that majority, so the generator's share of node 3 delays no commit. Each report names the leader.

## Cluster benchmarks (design 15.4)

**Method.** The open-loop generator (design 15.2) sends at a fixed rate whatever happens to earlier requests,
and times each operation from when it was due, so a stall shows in the tail instead of quietly lowering the
load. Each offered rate runs for 5 s of warm-up and 20 s of measurement, over 10,000 keys of 20 bytes with
100-byte values chosen uniformly; TarsDB is driven through 64 client sessions, etcd through its Java client.
TarsDB reads use ReadIndex; etcd reads are linearizable, its default. Both systems run on the same three machines, with fsync on.

**How to read the tables.** A system is saturated when its latency jumps by orders of magnitude: it is then
taking requests in faster than it finishes them, and the backlog grows for as long as the load lasts. The
percentiles count only operations that succeeded; operations that timed out (after 10 s) are counted
separately, so above saturation etcd's percentiles describe its survivors. Each step offers 20 s × the rate:
320,000 operations at 16,000 a second.

### Writes

![Write latency against offered load](2026-12-22-azure/write.svg)

| offered/s | TarsDB p50 / p99 / p99.9 ms | etcd p50 / p99 / p99.9 ms | etcd timed out |
|---:|---|---|---:|
| 500 | 1.3 / 4.8 / 7.8 | 1.6 / 5.2 / 8.1 | 0 |
| 1,000 | 1.2 / 4.9 / 14 | 1.8 / 5.8 / 9.3 | 0 |
| 2,000 | 1.8 / 27 / 32 | 2.1 / 6.3 / 11 | 0 |
| 4,000 | 3.3 / 33 / 57 | 3.5 / 11 / 16 | 0 |
| 8,000 | 2.8 / 29 / 50 | 6.9 / 401 / 574 | 0 |
| 16,000 | 2,919 / 4,882 / 4,899 | 883 / 9,630 / 10,360 | 103,950 (32%) |

TarsDB saturates between 8,000 and 16,000 writes a second. etcd's tail begins to grow at 8,000 (p99 401 ms),
and at 16,000 a third of its writes time out.

### Reads

![Read latency against offered load](2026-12-22-azure/read.svg)

| offered/s | TarsDB p50 / p99 / p99.9 ms | etcd p50 / p99 / p99.9 ms | etcd timed out |
|---:|---|---|---:|
| 500 | 1.5 / 5.1 / 7.6 | 1.3 / 4.9 / 7.8 | 0 |
| 1,000 | 1.5 / 5.4 / 8.7 | 1.3 / 5.2 / 8.2 | 0 |
| 2,000 | 2.0 / 5.9 / 14 | 1.4 / 5.8 / 10 | 0 |
| 4,000 | 2.0 / 6.1 / 8.6 | 2.4 / 7.9 / 13 | 0 |
| 8,000 | 2.1 / 6.1 / 9.5 | 3.9 / 15 / 44 | 0 |
| 16,000 | 2.6 / 23 / 32 | 1,219 / 10,461 / 10,637 | 109,384 (34%) |

At low load etcd answers reads slightly faster; TarsDB's read latency stays almost flat up to 16,000 a
second, where etcd is past saturation. Why TarsDB's reads scale further has not been profiled.

### YCSB-A: 50% reads, 50% updates (latency of the updates)

![YCSB-A latency against offered load](2026-12-22-azure/ycsb-a.svg)

| offered/s | TarsDB p50 / p99 / p99.9 ms | etcd p50 / p99 / p99.9 ms | etcd timed out |
|---:|---|---|---:|
| 500 | 1.9 / 5.4 / 7.9 | 1.6 / 5.5 / 7.5 | 0 |
| 1,000 | 1.8 / 5.7 / 22 | 1.7 / 5.5 / 8.3 | 0 |
| 2,000 | 1.8 / 5.5 / 8.6 | 2.0 / 6.9 / 12 | 0 |
| 4,000 | 2.3 / 28 / 32 | 3.3 / 10 / 22 | 0 |
| 8,000 | 6.6 / 32 / 37 | 6.2 / 40 / 69 | 0 |
| 16,000 | 2,865 / 4,920 / 5,000 | 1,903 / 11,031 / 11,174 | 165,796 (52%) |

### YCSB-B: 95% reads, 5% updates (latency of the updates)

![YCSB-B latency against offered load](2026-12-22-azure/ycsb-b.svg)

| offered/s | TarsDB p50 / p99 / p99.9 ms | etcd p50 / p99 / p99.9 ms | etcd timed out |
|---:|---|---|---:|
| 500 | 1.9 / 5.3 / 7.8 | 1.6 / 4.6 / 6.8 | 0 |
| 1,000 | 1.8 / 5.8 / 14 | 1.6 / 4.9 / 10 | 0 |
| 2,000 | 1.9 / 5.1 / 6.9 | 1.7 / 5.4 / 8.4 | 0 |
| 4,000 | 1.9 / 5.0 / 6.9 | 2.4 / 6.8 / 14 | 0 |
| 8,000 | 2.0 / 6.9 / 37 | 3.9 / 12 / 24 | 0 |
| 16,000 | 11 / 96 / 111 | 5,411 / 10,192 / 10,360 | 47,990 (15%) |

The read reports' own read columns are in `tars-ycsb-a.md`, `tars-ycsb-b.md` and the etcd equivalents.

### Failover time

From the SIGKILL of the leader to the first write, sent after it, that succeeds, over 20 trials
(`tars-failover.md`). The clock starts when the kill command returns; that command, an ssh to the leader's
machine, took 0.26–0.53 s and is not counted.

| | ms |
|---|---:|
| fastest | 1,101 |
| median | 1,583 |
| slowest | 2,853 |

The trials fall in two groups: ten between 1.10 and 1.58 s and nine between 2.02 and 2.07 s, with one at
2.85 s. The groups are about 500 ms apart, which is the client's timeout per attempt (ADR 0042): a likely
reading is that the second group's first attempt after the election went to a node that was not yet the
leader. That is not yet verified.

## Storage engine benchmarks (design 15.3)

One machine (node 1, its local SSD), no cluster running. One million keys of 20 bytes with 100-byte values;
16 clients, closed loop; every write synced before it is acknowledged. Both engines: 16 MiB memtable,
4 KiB blocks, 64 MiB block cache, 10 bloom bits per key, no compression, the same level sizes
(`engine.md` lists them).

| workload | TarsDB ops/s | RocksDB ops/s | TarsDB p50 / p99 µs | RocksDB p50 / p99 µs |
|---|---:|---:|---|---|
| random fill | 11,480 | 11,523 | 598 / 26,863 | 826 / 20,127 |
| sequential fill | 11,533 | 11,548 | 597 / 27,135 | 814 / 20,511 |
| overwrite | 11,508 | 11,522 | 596 / 26,959 | 825 / 20,079 |
| random read, cold cache | 82,553 | 180,302 | 9 / 25 | 10 / 33 |
| random read, warm cache | 159,222 | 190,391 | 5 / 13 | 10 / 25 |
| read missing keys | 206,134 | 612,953 | 3 / 16 | 2 / 11 |
| scan of all keys | 1,076,459 | 1,838,441 | | |
| YCSB 50/50 | 22,942 | 22,865 | 594 / 25,279 (writes) | 927 / 15,991 (writes) |
| YCSB 95/5 | 93,125 | 127,112 | 573 / 25,503 (writes) | 2,097 / 4,883 (writes) |

| measure | TarsDB | RocksDB |
|---|---:|---:|
| write amplification after overwrite | 3.20 | 2.41 |
| space amplification after overwrite | 1.52 | 1.65 |
| read amplification | 2.77 files, 0.94 blocks per read | 1.02 blocks per read |
| bloom filter false positives (missing keys) | 0.828% | not reported |
| reopen after a clean shutdown | 252 ms | 139 ms |
| reopen replaying the log | 19.7 ms for 1,093 KiB | 162 ms for 12,857 KiB |

Writes are bound by the disk's synchronous writes and the two engines match. On reads RocksDB is ahead on
throughput, but its read p99.9 reaches 14 ms (cold cache, `engine.md`), a tail TarsDB's reads do not have.

## Tuning experiments (design 15.5)

Four experiments, each changing one thing and measured before and after with flame graphs, are written up in
[`docs/tuning/`](../tuning/): pipelined AppendEntries, encoding each message once at its exact size, ZGC
against G1, and bloom filters at 6, 10 and 14 bits per key. They were measured on the development machine
(ADR 0057), where three nodes shared one disk; their before-and-after comparisons hold there, but their
absolute numbers are not comparable with this page.

## Open findings

1. **TarsDB's write p99 of 27–33 ms from 2,000 writes a second: found.** Not garbage collection and not
   memtable flushes (3% of slow writes overlap either). Each node's log fsync rate stops at 1,333 a second,
   and there about 1% of fsyncs take 10–25 ms. These machines' local SSD allows 4,000 operations a second,
   and an append that grows the log file costs three disk writes per fsync (measured on ext4: 6,002 writes
   for 2,000 fsyncs; a file written to full size in advance needs 4,000). The investigation, its tools and
   data (`tail-*` files) are in [ADR 0059](../adr/0059-write-tail-investigation.md). **Fixed** by
   [ADR 0060](../adr/0060-preallocated-log-segments.md): 1.01 disk writes per fsync, and write p99 at 2,000
   writes a second 28 → 5–6 ms ([tuning write-up 4](../tuning/4-preallocated-log.md), `prealloc-*` files). The
   p99.9 (15–60 ms) did not improve; GC pauses are the first suspect, not yet tested.
2. **2.77 files examined per read.** A TarsDB read looks in almost three sorted tables before it finds the
   key, where RocksDB reads about one block. Why RocksDB consults fewer tables is not yet established; this
   is the first place to look for the read gap.
3. **Not yet measured** from design 15.4: the five-node cluster, group commit on and off, ReadIndex against
   lease reads, values of 1 KiB and 16 KiB, recovery time against lag, snapshot transfer time, and failover
   over 50 trials rather than 20.

## Reproducing

```bash
mvn -B package -DskipTests
deploy/azure/bench.sh up && deploy/azure/bench.sh run && deploy/azure/bench.sh down
tools/results-charts.py docs/results/<date>-azure
```

`deploy/azure/bench.sh` lists its settings at the top; `TARS_AZURE_FAKE=docker` runs the same steps on local
containers to check the scripts without a cloud account.
