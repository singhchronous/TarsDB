# 0055. Metrics without a library, the dashboard, and the open-loop cluster benchmarks

- **Status:** accepted
- **Date:** 2026-12-21
- **Design section:** 16.2, 16.4, 15.2, 15.4, 15.6

## Context

Design 16.2 lists the metrics each node exposes (Raft, log, engine, requests, network, JVM) and 16.4 asks for
a Grafana dashboard kept in the repository. Design 15.2 asks for a load generator that sends at a fixed rate
and times each request from when it was due, and 15.4 for cluster experiments with etcd as the reference.
None of these say how the metrics are produced, how they reach Prometheus, how load is spread over client
sessions, or how etcd is driven.

## Decision

- **Hand-written Prometheus text, no client library.** `tars-common` has `Histogram` (fixed buckets: 17
  latency bounds from 50 µs to 10 s, and powers of two to 4096 for counts) and `PrometheusText`, which writes
  families, samples and cumulative histogram buckets with escaping. Both are plain data with no clock or
  thread, so the core modules can hold them under the determinism rules. A client library would bring
  threads and statics into those modules.
- **Who counts what.** The log measures each flush from hand-off to completion with the clock the node gives
  it (`measureFlushesWith`), and counts records per flush and segments. The engine counts lookups the bloom
  filter answered (`Lookup.Missing.byFilter`) and memtable bytes. The state machine counts duplicates
  suppressed and active sessions. `RaftNode` times each client request from arrival to reply, by operation
  and result, and each read's wait by mode. It counts elections started and leader changes, and writes the
  whole node's page in `writeMetrics`. The TCP network counts frames sent, received and dropped, connections
  made and queue depth for each peer, using atomics because it is threaded. The server reads collection
  times from the JVM's notifications, plus heap, non-heap and buffer pools.
- **`/metrics` on the status port.** The node's part is written on its event loop, so all of it comes from
  one moment. The network and JVM parts are added after, from their own threads. Every sample carries a
  `node` label. The page passes `promtool check metrics`.
- **Monitoring is optional.** `deploy/compose.yaml` has `prometheus` and `grafana` under the `monitoring`
  profile, bound to 127.0.0.1. Grafana is provisioned with the datasource and `deploy/monitoring/grafana/
  dashboards/tarsdb.json`, whose four rows are cluster state, requests, log and fsync (with network), and
  engine internals (with GC).
- **The open-loop generator** (`tars-bench`, `OpenLoop`) parks until each operation is due, sends it without
  waiting, and records the time from due to answer in an HdrHistogram `Recorder`. If the generator falls
  behind, it sends the late operations at once and still times them from when they were due. The warm-up is
  recorded and then thrown away. `OpenLoopTest` checks with a stalling fake target that a 500 ms stall shows
  in hundreds of operations, not one.
- **TarsDB under load** is many sessions of the unchanged client library on a few event loops (default 64
  on 4). An operation that finds every session of its loop busy waits in that loop's queue, and the wait
  counts.
- **etcd as the reference** is driven through jetcd 0.8.8 with a 10 s deadline. Its reads are linearizable
  by default, like ReadIndex. `deploy/etcd/compose.yaml` starts three members of etcd v3.7.5. jetcd's own
  dependencies disagree on gRPC, Guava, Protobuf and Netty versions, so `tars-bench` pins the newest of each
  to keep the build's dependency-convergence rule. The jar's main is now `Bench`, with `engine` and
  `cluster` commands.
- **Failover time** kills the leader's container with SIGKILL and times from the kill to the first
  successful write sent after it. It is for TarsDB in Docker only; etcd's comes with the results in 9b.

## Consequences

- Write-stall *time* is not measured, because the engine has no clock. The stall state is a gauge, and
  rejected writes show as `busy` results.
- The flush histogram includes time queued behind an earlier flush. That is the latency a write sees, not
  the device's.
- Monitoring buckets are fixed and coarse. Benchmark percentiles come from HdrHistogram, never from the
  dashboard.
- Attaching async-profiler to a running node pauses it: one run showed p99 at 423 ms against 21 ms without
  the profiler. Profiled runs are never used for latency figures.
