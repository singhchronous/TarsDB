# TarsDB benchmark results

The results page of design 15.7: the test machines, one table per benchmark family, latency against offered
load for the three-node cluster, the failover distribution, and the tuning write-ups. Every number here is
copied from a report in [`2026-12-22-azure/`](2026-12-22-azure/), which records the exact command, Java
version, flags and data size beside it (design 15.1).

## Summary

- **Three-node cluster, every write on disk on a majority before it is acknowledged.** Up to 8,000 writes a
  second TarsDB's median stays at 1.9–2.4 ms and its p99 at 4.2–17 ms; etcd's median is 2.5–7.4 ms and its
  p99 6.2–56 ms on the same machines. At 16,000 operations a second both are saturated.
- **The write tail is fixed.** It came from the disk's cap of 4,000 operations a second, reached at 1,333
  fsyncs because each append that grew the log cost three disk writes
  ([ADR 0059](../adr/0059-write-tail-investigation.md)). Log segments are now filled with zeros ahead of the
  records, so an fsync costs one disk write ([ADR 0060](../adr/0060-preallocated-log-segments.md),
  [tuning write-up 4](../tuning/4-preallocated-log.md)): write p99 at 2,000 a second went from 28 ms to 4.5 ms.
- **The remaining p99.9 is garbage collection.** With ZGC instead of G1, write p99.9 falls from 34 to 11 ms at
  2,000 a second and from 67 to 20 ms at 4,000 ([below](#garbage-collection-and-the-slowest-writes)).
- **Failover:** a median of 2.0 s and a maximum of 2.8 s from killing the leader to the first successful
  write on the new one, over 50 trials.
- **Storage engine against RocksDB, one machine:** the same write throughput, about 11,500 synchronous writes a
  second. With 16 clients RocksDB reads faster, because its clients read on their own threads while TarsDB's
  engine serves everything on one thread (design 5.5); with one client each, TarsDB reads 19% faster and
  rules out missing keys 25% faster.
- **Not measured:** the five-node cluster of design 15.4. The subscription allows six vCPUs in a region, and
  five 2-vCPU nodes need ten.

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

All four mixes were measured in one run on 2026-12-22, after ADR 0060, and etcd in the same run. A first
run on the same kind of machines, before ADR 0060, is in git history; medians in this run are 0.6–0.9 ms
higher for both systems, likely a different network path between this deployment's machines, so compare
systems within one run, not across runs.

### Writes

![Write latency against offered load](2026-12-22-azure/write.svg)

| offered/s | TarsDB p50 / p99 / p99.9 ms | etcd p50 / p99 / p99.9 ms | etcd achieved/s | etcd timed out |
|---:|---|---|---:|---:|
| 500 | 2.0 / 4.3 / 6.6 | 2.5 / 6.2 / 8.8 | 500 | 0 |
| 1,000 | 2.0 / 4.2 / 10 | 2.6 / 6.4 / 11 | 1,000 | 0 |
| 2,000 | 1.9 / 4.5 / 32 | 3.0 / 7.1 / 12 | 2,000 | 0 |
| 4,000 | 2.0 / 9.8 / 15 | 4.2 / 13 / 22 | 4,000 | 0 |
| 8,000 | 2.4 / 17 / 60 | 7.4 / 56 / 94 | 8,000 | 0 |
| 16,000 | 752 / 1,390 / 1,411 | 2,154 / 11,258 / 11,325 | 6,629 | 187250 (59%) |

TarsDB's p99 stays under 10 ms to 4,000 writes a second and reaches 17 ms at 8,000; etcd's reaches 13 ms at
4,000 and 56 ms at 8,000. At 16,000 a second both are past saturation: TarsDB serves every write but a backlog
grows to over a second, and etcd completes 6,629 a second while 59% of its writes time out. TarsDB's p99.9
(32 ms at 2,000, 60 ms at 8,000) is garbage collection; see below.

### Reads

![Read latency against offered load](2026-12-22-azure/read.svg)

| offered/s | TarsDB p50 / p99 / p99.9 ms | etcd p50 / p99 / p99.9 ms | etcd achieved/s | etcd timed out |
|---:|---|---|---:|---:|
| 500 | 1.8 / 5.7 / 8.2 | 2.1 / 5.1 / 7.0 | 500 | 0 |
| 1,000 | 1.8 / 6.4 / 8.7 | 2.1 / 5.6 / 8.7 | 1,000 | 0 |
| 2,000 | 2.2 / 6.1 / 9.5 | 3.0 / 6.6 / 11 | 2,000 | 0 |
| 4,000 | 2.2 / 6.6 / 9.7 | 3.5 / 8.7 / 22 | 4,000 | 0 |
| 8,000 | 2.2 / 6.9 / 9.3 | 4.7 / 12 / 25 | 8,000 | 0 |
| 16,000 | 479 / 1,119 / 1,139 | 4,983 / 8,565 / 8,741 | 15,998 | 48 (0%) |

Up to 8,000 a second TarsDB reads at a 1.8–2.2 ms median with p99 under 7 ms. In this run it saturated at
16,000 a second too, with no read timed out but a backlog of about half a second. 16,000 is at the edge of
what the cluster serves: the read-mode run below, on a fresh cluster, read at 16,000 a second at a 2.2 ms
median, and so did the first run. etcd is past saturation at 16,000.

### YCSB-A: 50% reads, 50% updates (latency of the updates)

![YCSB-A latency against offered load](2026-12-22-azure/ycsb-a.svg)

| offered/s | TarsDB p50 / p99 / p99.9 ms | etcd p50 / p99 / p99.9 ms | etcd achieved/s | etcd timed out |
|---:|---|---|---:|---:|
| 500 | 2.0 / 6.2 / 8.4 | 2.5 / 5.5 / 7.9 | 500 | 0 |
| 1,000 | 2.0 / 6.7 / 35 | 2.5 / 5.8 / 7.7 | 1,000 | 0 |
| 2,000 | 2.0 / 6.3 / 8.9 | 2.7 / 6.5 / 11 | 2,000 | 0 |
| 4,000 | 2.0 / 6.1 / 7.8 | 3.5 / 9.9 / 27 | 4,000 | 0 |
| 8,000 | 2.3 / 9.3 / 38 | 6.1 / 47 / 155 | 8,000 | 0 |
| 16,000 | 485 / 1,034 / 1,064 | 3,534 / 9,890 / 10,150 | 5,581 | 208375 (65%) |

### YCSB-B: 95% reads, 5% updates (latency of the updates)

![YCSB-B latency against offered load](2026-12-22-azure/ycsb-b.svg)

| offered/s | TarsDB p50 / p99 / p99.9 ms | etcd p50 / p99 / p99.9 ms | etcd achieved/s | etcd timed out |
|---:|---|---|---:|---:|
| 500 | 2.0 / 5.5 / 7.2 | 2.5 / 5.5 / 6.9 | 500 | 0 |
| 1,000 | 2.1 / 5.7 / 36 | 2.5 / 4.9 / 8.2 | 1,000 | 0 |
| 2,000 | 2.0 / 5.9 / 7.8 | 2.6 / 5.9 / 8.2 | 2,000 | 0 |
| 4,000 | 2.0 / 6.1 / 26 | 3.1 / 7.0 / 11 | 4,000 | 0 |
| 8,000 | 2.0 / 5.7 / 7.3 | 4.2 / 14 / 63 | 8,000 | 0 |
| 16,000 | 338 / 929 / 953 | 52 / 3,664 / 3,764 | 16,000 | 0 |

The reports' read columns for the mixed workloads are in `tars-ycsb-a.md`, `tars-ycsb-b.md` and the etcd
equivalents.

### Group commit on and off

Design 15.4 asks how much batching fsyncs helps. `raft.groupCommit=false` (ADR 0061, for this measurement
only) makes every log flush carry one record. Writes, fresh cluster for each setting (`groupcommit-*.md`):

| offered/s | on: p50 / p99 / p99.9 ms | off: achieved/s | off: p50 / p99 / p99.9 ms | off: unfinished |
|---:|---|---:|---|---:|
| 500 | 2.0 / 4.5 / 6.8 | 500 | 2.1 / 5.8 / 8.4 | 0 |
| 1,000 | 2.0 / 4.4 / 12 | 1,000 | 2.0 / 5.5 / 13 | 0 |
| 2,000 | 2.0 / 4.8 / 38 | 2,000 | 2.1 / 11 / 44 | 0 |
| 4,000 | 2.1 / 29 / 75 | 4,000 | 351 / 420 / 428 | 0 |
| 8,000 | 2.5 / 19 / 72 | 5,376 | 11,996 / 18,455 / 18,589 | 52479 |

Without batching each node does one fsync per write, so the disk's cap of about 4,000 operations a second
(leader and follower each) becomes the write cap: at 4,000 writes a second a backlog builds (351 ms median),
and at 8,000 only 5,376 a second complete. With group commit one fsync carries several writes once load
rises, and 8,000 a second is served at a 2.5 ms median.

### ReadIndex against lease reads

Design 15.4 asks what a linearizable read costs. One fresh cluster, reads only (`readmode-*.md`):

| offered/s | ReadIndex p50 / p99 / p99.9 ms | lease p50 / p99 / p99.9 ms |
|---:|---|---|
| 500 | 1.8 / 3.8 / 23 | 1.0 / 2.6 / 5.0 |
| 1,000 | 1.7 / 3.9 / 6.5 | 1.0 / 2.7 / 5.0 |
| 2,000 | 2.1 / 4.0 / 6.1 | 1.0 / 2.6 / 4.9 |
| 4,000 | 2.0 / 3.9 / 6.2 | 0.9 / 2.6 / 4.8 |
| 8,000 | 2.1 / 4.3 / 6.6 | 0.9 / 2.5 / 4.8 |
| 16,000 | 2.2 / 4.5 / 6.7 | 1.0 / 2.8 / 7.0 |

A ReadIndex read waits for one heartbeat round to a majority, confirming the leader still leads (design 9.3);
a lease read skips it while the leader's lease holds, which is safe only while clocks drift less than the
bound of ADR 0046. The round costs about 1 ms at the median and 1.5 ms at p99, at every rate up to 16,000.

### Value sizes

Writes of 100-byte, 1 KiB and 16 KiB values, a fresh cluster for each size (`value-*.md`):

| offered/s | 100 B p50 / p99 / p99.9 ms | 1 KiB p50 / p99 / p99.9 ms | 16 KiB achieved/s | 16 KiB p50 / p99 / p99.9 ms |
|---:|---|---|---:|---|
| 500 | 2.0 / 4.6 / 8.2 | 2.0 / 5.8 / 16 | 500 | 2.3 / 13 / 81 |
| 1,000 | 2.0 / 4.0 / 13 | 2.0 / 5.7 / 19 | 1,000 | 2.4 / 25 / 40 |
| 2,000 | 2.0 / 4.4 / 31 | 2.0 / 6.0 / 29 | 2,000 | 3.5 / 46 / 58 |
| 4,000 | 2.0 / 12 / 97 | 2.1 / 9.6 / 43 | 2,068 | 10,477 / 15,116 / 18,354 |
| 8,000 | 2.4 / 18 / 53 | 2.5 / 25 / 46 | 0 | none completed |

100-byte and 1 KiB values behave alike up to 8,000 writes a second: the cost is per operation. With 16 KiB
values the bottleneck moves to bytes. At 2,000 a second the leader writes about 33 MB a second to its log,
which is the disk's limit (`CombinedTempDiskAndCachedWriteBytesPerSecond` = 32,768,000), and at 4,000 only
2,068 writes a second complete.

### Garbage collection and the slowest writes

The same writes with the default collector, G1, and with ZGC, whose pauses are under a millisecond, on a
fresh cluster each (`gcmode-*.md`, with every slow write in `gcmode-*-slow.csv` and every pause in the
`gc-node*.log` files):

| offered/s | G1 p50 / p99 / p99.9 / max ms | ZGC p50 / p99 / p99.9 / max ms |
|---:|---|---|
| 2,000 | 2.0 / 5.5 / 34 / 52 | 2.0 / 5.7 / 11 / 25 |
| 4,000 | 2.2 / 12 / 67 / 85 | 2.2 / 7.8 / 20 / 26 |

With ZGC the p99.9 falls by two thirds and the slowest write by half or more, so the slowest writes under G1
were the nodes' young-generation pauses (up to 84 ms in the leader's GC log during the main write runs). The development machine measured ZGC's
cost (tuning write-up 2): 13% more processor time and three times the heap. G1 stays the default; a
deployment that cares about p99.9 more than about processor time should run the nodes with
`-XX:+UseZGC`.

### Failover time

From the SIGKILL of the leader to the first write, sent after it, that succeeds, over 50 trials
(`tars-failover.md`). The clock starts when the kill command returns; that command, an ssh to the leader's
machine, took 0.26–0.55 s and is not counted.

| | ms |
|---|---:|
| fastest | 1,047 |
| median | 2,015 |
| slowest | 2,842 |

The trials fall in two groups: 23 between 1.51 and 1.58 s, and 24 between 2.01 and 2.08 s, with three
others (1.05, 2.64 and 2.84 s). The groups are 500 ms apart, which is the client's timeout per attempt
(ADR 0042): a likely reading is that in the second group the client's first attempt after the election went
to a node that was not the new leader, and it waited out that attempt. That is not yet verified.

## Storage engine benchmarks (design 15.3)

One machine (node 1, its local SSD), no cluster running. One million keys of 20 bytes with 100-byte values;
16 clients, closed loop, unless a row says 1 client; every write synced before it is acknowledged. Both
engines: 16 MiB memtable, 4 KiB blocks, 64 MiB block cache, 10 bloom bits per key, no compression, the same
level sizes (`engine.md` lists them).

| workload | TarsDB ops/s | RocksDB ops/s | TarsDB p50 / p99 µs | RocksDB p50 / p99 µs |
|---|---:|---:|---|---|
| random fill | 11,496 | 11,522 | 590 / 27,087 | 822 / 20,255 |
| sequential fill | 11,530 | 11,548 | 595 / 27,199 | 804 / 20,767 |
| overwrite | 11,514 | 11,523 | 589 / 27,087 | 822 / 20,255 |
| random read, cold cache | 80,657 | 183,484 | 8 / 23 | 10 / 29 |
| random read, warm cache | 149,388 | 186,213 | 4 / 19 | 10 / 27 |
| read missing keys | 436,067 | 686,344 | 1 / 8 | 2 / 11 |
| random read, warm cache, 1 client | 191,582 | 161,534 | 4 / 10 | 6 / 14 |
| read missing keys, 1 client | 619,639 | 494,245 | 1 / 6 | 1 / 10 |
| scan of all keys | 1,484,858 | 1,880,490 | | |
| YCSB 50/50 | 22,976 | 22,835 | 593 / 25,583 (writes) | 912 / 16,199 (writes) |
| YCSB 95/5 | 98,112 | 127,897 | 591 / 22,239 (writes) | 2,063 / 4,731 (writes) |

| measure | TarsDB | RocksDB |
|---|---:|---:|
| write amplification after overwrite | 3.20 | 2.41 |
| space amplification after overwrite | 1.52 | 1.65 |
| read amplification | 2.77 files checked, 0.94 blocks per read | 1.02 blocks per read |
| bloom filter false positives (missing keys) | 0.828% | not reported |
| reopen after a clean shutdown | 221 ms | 145 ms |
| reopen replaying the log | 21.4 ms for 1,092 KiB | 156 ms for 12,859 KiB |

**Reads: threads, not amplification** ([ADR 0061](../adr/0061-remaining-measurements.md)). "Files checked"
counts bloom-filter checks; a TarsDB read reads fewer data blocks than a RocksDB read (0.94 against 1.02).
The 16-client gap comes from threads: RocksDB's 16 clients read on 16 threads across both processors, while
TarsDB's engine serves every call on one event loop, by design (5.5), so it uses one processor for reads. With
one client each, both read on one thread, and TarsDB is faster: 192,000 warm reads a second against 162,000,
and 620,000 missing keys against 494,000.

**Writes** are bound by the disk's synchronous writes and the two engines match in throughput. TarsDB's write
p99 is higher (27 ms against 20 ms). The engine's own log, used only when the engine runs alone, does not
preallocate (ADR 0060), so it likely meets the same cost of a growing file that the Raft log did; that is not
yet measured.

## Tuning experiments (design 15.5)

Five experiments, each changing one thing and measured before and after, are written up in
[`docs/tuning/`](../tuning/): pipelined AppendEntries, encoding each message once at its exact size, ZGC
against G1, and bloom filters at 6, 10 and 14 bits per key, measured on the development machine (ADR 0057),
whose absolute numbers are not comparable with this page; and preallocated log segments, measured on these
machines ([write-up 4](../tuning/4-preallocated-log.md)).

## Open findings

1. **Failover's two groups, 500 ms apart.** The likely cause is the client's first attempt after an
   election going to a node that is not the new leader; a client log of each trial would confirm it, and a
   client that asks the node it reached for the leader would remove the second group.
2. **The engine's write p99** (27 ms against RocksDB's 20 ms) in the engine-alone benchmark, likely the
   growing log file of ADR 0059 in the engine's own log.
3. **Not measured:** the five-node cluster (the subscription's six vCPUs per region are not enough).

## Reproducing

```bash
mvn -B package -DskipTests
deploy/azure/bench.sh up
deploy/azure/bench.sh run machine tars failover etcd groupcommit readmodes values gc engine
deploy/azure/bench.sh down
tools/results-charts.py docs/results/<date>-azure
```

`deploy/azure/bench.sh` lists its settings at the top; `TARS_AZURE_FAKE=docker` runs the same steps on local
containers to check the scripts without a cloud account.
