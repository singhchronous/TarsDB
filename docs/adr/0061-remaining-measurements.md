# 0061. The rest of design 15.4: group commit off, read modes, value sizes, collectors, one-client engine reads

- **Status:** accepted
- **Date:** 2026-12-22
- **Design section:** 15.3, 15.4, 15.7, 5.5, 7.6

## Context

After ADR 0060 the published tables had to be measured again, and design 15.4 still listed experiments with
no results: group commit on and off, ReadIndex against lease reads against writes, value sizes of 100 bytes,
1 KiB and 16 KiB, the five-node cluster, and failover over 50 trials. Two findings were also open: the slowest
0.1% of writes (15–60 ms), and the engine benchmark's read gap against RocksDB, which the page put down to
"2.77 files examined per read".

## Decision

- **Group commit can be switched off for a measurement**: `LogOptions.groupCommit`, `raft.groupCommit`, true
  by default. Off, each record is its own step and a flush takes the steps up to the first record, so every
  flush carries exactly one record. Never off in production; the log's crash test runs both ways.
- **New suites** in `deploy/azure/node.sh`, each on a fresh cluster: `groupcommit` (writes, on and off),
  `readmodes` (reads by ReadIndex and by lease), `values` (writes of 100 B, 1 KiB, 16 KiB), and `gc` (writes
  with G1 and with ZGC, slow writes recorded). `tars-start` takes `key=value` config lines and `jvm:` flags.
  Failover runs 50 trials.
- **The engine benchmark adds one-client read phases**, warm and missing keys. TarsDB's engine serves every
  call on one event loop (design 5.5); RocksDB's clients each read on their own thread. With 16 clients on a
  2-vCPU machine the comparison is one thread against two processors; with one client it is thread against
  thread. "Files examined" is renamed "files checked": it counts bloom-filter checks, not reads.
- **The five-node cluster is not measured**: the subscription allows six vCPUs per region, and five nodes of
  two vCPUs need ten. The results page says so.
- **Robust runs.** After an overloaded run the generator once hung while closing its clients, for an hour,
  and a stopped suite lost a whole run's results when the machines were deleted before fetching. Now the
  generator writes its report before closing, closes each client lane on its own event loop before stopping
  its timers, gives up closing after 10 s and exits; each benchmark on the machines is stopped after an hour;
  a failed suite no longer stops the others; and results are always fetched before `run` returns.

## Consequences

Measured on 2026-12-22 ([results page](../results/README.md)):

- Group commit off saturates between 2,000 and 4,000 writes a second (one fsync per write against the disk's
  4,000 operations); on, 8,000 a second is served at a 2.5 ms median.
- A ReadIndex read costs about 1 ms more than a lease read at the median, 1.5 ms at p99, at every rate.
- 16 KiB values reach the disk's 32 MB a second at about 2,000 writes a second; 100 B and 1 KiB behave alike.
- ZGC cuts write p99.9 by about two thirds (34 → 11 ms at 2,000 a second), so the slowest writes were G1's
  pauses. G1 stays the default (tuning write-up 2 measured ZGC's processor and memory cost); the page
  recommends ZGC where p99.9 matters most.
- With one client each, TarsDB's engine reads 19% faster than RocksDB on warm keys and 25% faster on missing
  keys. The 16-client gap is the single event loop, a design trade-off (determinism), not read amplification.
