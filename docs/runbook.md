# TarsDB runbook

One short entry per situation (design 16.6): what you see, how to confirm, what to do. The tools:

- `tars status` asks every node in the client configuration for its role, term, leader, commit, applied and
  last log index, and marks a node that is down or has stopped after a failure.
- Each node's metrics port (`listen.metrics`; 7201 to 7203 in the Docker cluster) answers `/healthz` (the
  process is up and its event loop answers within a second), `/readyz` (it knows a leader and has applied
  up to its commit index), `/status` and `/metrics` (Prometheus text). `deploy/monitoring/` has a Grafana
  dashboard over them.
- Each node logs its role, term and leader changes, and the reason if it stops.
- `tars verify <data-dir>` checks every checksum of a stopped node's files; `tars dump-log <dir>` and
  `tars dump-sst <file>` print what is in them.

A rule that applies to every entry: **never delete a node's data directory and restart it under the same node
id.** A node that forgot its disk may have forgotten a vote it cast in the current term, and voting again
could elect two leaders in one term (design 3.5). The `node.id` file stops a node starting on another node's
directory, but not this.

---

## No leader

**You see:** every write fails or times out; `tars status` shows no node as `LEADER`, or the nodes disagree on
the term and it keeps rising.

**Confirm:**
1. `tars status`: how many nodes answer? A leader needs a majority: 2 of 3, 3 of 5.
2. If a majority answers but none leads, check that they can reach each other: `tars_net_connects_total`
   rising and `tars_net_received_total` flat between two nodes means messages are not arriving.
3. `tars_raft_elections_started_total` rising on every node means elections start but none finishes.

**Do:** bring back enough nodes for a majority, or repair the network between them. Nothing else can help:
without a majority Raft deliberately makes no progress, because any progress could be lost. Writes clients
sent meanwhile were not acknowledged, and clients retry them with the same session id, so none is applied
twice.

## Repeated leader changes

**You see:** `tars_raft_leader_changes_total` rising on its own; client latency spikes each time; the node logs
show a new leader every few seconds.

**Confirm:** a leader loses its place when its followers stop hearing from it for an election timeout. Look at
the leader just before each change:
1. `tars_log_flush_seconds`: fsyncs taking hundreds of milliseconds (a failing or saturated disk).
2. `tars_jvm_gc_seconds`: collection pauses as long as the election timeout.
3. `tars_net_dropped_total` and `tars_net_queued` towards each follower: loss or a backlog on the network.

**Do:** fix whichever of the three it is. A disk at its operation limit: see "Writes slow" below. Long pauses:
a larger heap, or ZGC (`-XX:+UseZGC`), which on the benchmark machines kept the slowest writes 3× faster than
G1 ([results](results/README.md)). If the timeouts are simply too short for this network, raise
`raft.electionTicks` (the range an election timeout is drawn from, in ticks) on every node, keeping it the
same everywhere.

## A follower lagging

**You see:** on the leader, `tars_raft_follower_lag{peer=N}` growing or staying high; on that follower,
`/readyz` failing and `tars_raft_applied_index` behind the leader's.

**Confirm:**
1. Is it receiving entries at all? Its `tars_net_received_total` from the leader.
2. Is it catching up by snapshot? `tars_snapshot_installs_total` on the follower and
   `tars_snapshot_sent_total` on the leader rising mean a snapshot is in progress: the leader has already
   discarded the entries the follower needs, so it sends its engine's files in chunks instead.
3. Is its disk slower than the others'? Compare `tars_log_flush_seconds` across nodes.

**Do:** a follower in the middle of a snapshot needs only time: transfers resume where they stopped. A
follower on a slow disk will lag under steady load; move it to a faster disk. A lagging follower costs no
safety and, while the other two keep up, no latency: a write commits on the fastest majority.

## Writes slow or stalled

**You see:** write latency rising while reads stay fast; requests answered "busy".

**Confirm:**
1. `tars_engine_write_stall{state="slowdown"}` or `{state="stop"}` at 1 on a node: level 0 of its engine
   has too many files, or too many memtables are waiting to be flushed, and the engine is holding writes back
   until compaction catches up (design 6.11).
2. `tars_engine_level_files{level="0"}` high, and `tars_engine_compaction_written_bytes_total` growing slower
   than `tars_engine_user_bytes_total` times the usual write amplification: compaction is falling behind.
3. If neither, `tars_log_flush_seconds`: the log's fsyncs. A rate of `tars_log_flushes_total` that stops
   growing while load grows is a disk at its operation limit (postmortem 2).

**Do:** a stall is the engine protecting itself: reduce the write rate until it clears, or give the node more
disk throughput. A disk at its operation limit: check that log preallocation is on (`raft.preallocateBytes`,
64 KiB by default); without it each fsync of the log costs three disk operations instead of one.

## Node stopped: checksum failure or failed fsync

**You see:** `tars status` shows the node as `FAILED: ...` or down; its log says "node stopped after a failure"
with a `CorruptionException` or an I/O error.

**Confirm:** a node stops on purpose when it cannot trust its disk: a checksum that does not match, or an
fsync that failed (after which the kernel may have dropped the data it was asked to keep, design 7.7). With
the node stopped, run `tars verify <data-dir>`: it checks every checksum and names the damaged files.

**Do:**
1. A failed fsync with `tars verify` clean: the disk may have recovered. Restart the node; it replays its log
   and catches up from the leader. If it fails again, treat the disk as broken.
2. Damage that `tars verify` reports: treat the node as lost. Do not repair files by hand and do not restart it
   on an emptied directory (see the rule at the top). The cluster continues on the remaining majority: a
   three-node cluster with one node lost still serves every read and write, but survives no further loss.
   Membership changes, which would let a fresh node take the lost one's place, are not built (design 17.3), so
   restoring full redundancy means a new cluster: start three nodes with new data directories and a new
   cluster id, and copy the data across through the client.

## Disk filling up

**You see:** the data disk's free space falling; `tars_log_segments` growing on one node.

**Confirm:**
1. A log segment is deleted once every entry in it is committed, in the engine's flushed SSTables, and older
   than the retention window (design 10.2; `raft.logRetention`, the newest 100,000 entries by default). So
   `tars_raft_snapshot_index`, the last entry dropped, should advance with the commit index, about 100,000
   entries behind it. If it does not, look in the node's log for an error from the engine's flushes.
2. The retention window itself: with large values, 100,000 entries is a lot of disk. A follower that falls
   further behind than the window is sent a snapshot instead, so a smaller window costs only more snapshots.
3. The engine's share: `tars_engine_level_bytes` summed over levels, against the live data size. Space
   amplification above about 1.5 means compaction has not yet reclaimed overwritten and deleted keys.

**Do:** lower `raft.logRetention` if the window is what fills the disk. If the engine is not flushing, restart
the node; the log keeps every entry the engine has not yet flushed, so nothing is lost meanwhile. Give the
disk room before it is full: a node that cannot write stops, like any node whose disk fails.
