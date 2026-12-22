# Architecture decision records

Each record is one decision: the problem, what was chosen, what was rejected and why, and what follows. The
design document is the plan; these records are the amendments to it. Together they are the complete design.

**Kind** says how a record relates to the design:

- **Records**: the design already made this choice; the record keeps its reasoning next to the code.
- **Fills a gap**: the design is silent or leaves details open; the record settles them.
- **Changes**: the record departs from what the design says, and explains why.

Start a new record from [0000-template.md](0000-template.md), take the next number, and add a line to both
tables below.

## By design section

Read this beside the design document: when you reach a section, it lists the records that settle or change
it. A record marked **Changes** means the design's text there is no longer what the code does.

| Design section | ADRs | What they add or change |
| --- | --- | --- |
| 2.4 Why Java | [0001](0001-java-25.md) | Java 25, no preview features |
| 3.2 Non-goals | [0015](0015-fixed-membership.md) | Membership fixed by configuration |
| 4.1 How a write reaches the disk | [0025](0025-simulated-disk-crash-model.md) | Exactly what the simulated disk keeps and loses in a crash |
| 4.4 The LSM tree | [0005](0005-lsm-tree.md) | Why an LSM tree |
| 4.8 Raft in brief | [0004](0004-raft.md) | Raft with PreVote, CheckQuorum, ReadIndex |
| 5.1–5.5 Layers, Env, event loop | [0002](0002-single-threaded-core-behind-env.md) | Single-threaded core behind Env |
| 5.2 The environment interface | [0024](0024-group-commit-as-a-task.md) | Log flushing runs as one TaskRunner task |
| 5.3 Modules | [0016](0016-package-and-group-io-tarsdb.md), [0020](0020-tars-log-module.md), [0041](0041-client-protocol-and-key-namespace.md), [0053](0053-server-process-config-and-client-commands.md) | Package root `io.tarsdb`; **Changes**: new module `tars-log` between env and storage/raft; the client protocol lives in tars-common; tars-server depends on tars-client |
| 5.4 The determinism rules | [0018](0018-strict-determinism-rules.md) | **Changes**: stricter bans than the design's wording |
| 5.6 The Raft core | [0003](0003-raft-core-pure-step-function.md), [0036](0036-election-only-raft-core.md), [0037](0037-raft-records-and-node-durability.md), [0040](0040-replication-details.md) | Pure step function returning a Ready batch; its fields grow with the milestones; promises wait for everything appended so far; flushes reported by index; stale held-back promises dropped |
| 5.7 Threads in the real runtime | [0024](0024-group-commit-as-a-task.md), [0034](0034-background-work-and-back-pressure.md) | No log writer thread; one in-flight flush task; one background job and one deletion task |
| 6.1 Interface | [0029](0029-point-in-time-scans.md), [0033](0033-scans-pin-their-files.md) | Scans see the engine as of the moment they begin, and must be closed |
| 6.2 Keys inside the engine | [0030](0030-sstable-byte-layout.md) | On disk: user key, then 8 bytes of sequence << 8 \| type |
| 6.4 The engine's own WAL | [0007](0007-raft-log-is-the-wal.md), [0020](0020-tars-log-module.md), [0026](0026-engine-log-numbering-and-dropping.md) | Off under Raft; built on `tars-log`; segments keep their own numbers and are dropped once flushed |
| 6.5 SSTable file format | [0017](0017-little-endian-fixed-integers.md), [0027](0027-xxh64-for-bloom-filters.md), [0030](0030-sstable-byte-layout.md), [0057](0057-tuning-experiments.md) | Little-endian; XXH64 for the filter; exact footer, index, filter and properties layout; bloom bits per key is an engine setting, 10 by default, probes stored per filter |
| 6.7 Levels and compaction | [0006](0006-leveled-compaction.md), [0029](0029-point-in-time-scans.md), [0032](0032-compaction-picking.md), [0033](0033-scans-pin-their-files.md) | Leveled compaction; scans merge every source; ties, rotation and output cuts; versions kept for open scans |
| 6.8 The manifest | [0026](0026-engine-log-numbering-and-dropping.md), [0028](0028-manifest-format-and-life-cycle.md) | Log number semantics; manifest byte format, rewritten at every open |
| 6.9 The ordering rule | [0028](0028-manifest-format-and-life-cycle.md), [0033](0033-scans-pin-their-files.md), [0034](0034-background-work-and-back-pressure.md) | One background job at a time owns the manifest; inputs deleted once no scan reads them |
| 6.10 Recovery | [0026](0026-engine-log-numbering-and-dropping.md), [0028](0028-manifest-format-and-life-cycle.md) | Obsolete segments deleted unread; a fresh manifest at every open |
| 6.11 Back-pressure | [0034](0034-background-work-and-back-pressure.md) | A stall level the caller obeys; a slowdown is 1 ms per write |
| 6.12 Files on disk | [0022](0022-segment-header-and-names.md), [0026](0026-engine-log-numbering-and-dropping.md), [0028](0028-manifest-format-and-life-cycle.md) | `.wal` numbers are separate from `.sst` numbers; `CURRENT` holds a name and a newline |
| 7 The Raft log and durability | [0020](0020-tars-log-module.md) | The log is a shared module used by both engine and Raft |
| 7.1–7.2 What survives, record format | [0008](0008-term-and-vote-in-log-stream.md) | Term and vote as records in the log stream |
| 7.2 Raft record payloads | [0037](0037-raft-records-and-node-durability.md) | Byte layout of `ENTRY` and `HARD_STATE`; an empty command is a no-op |
| 7.2 Record format | [0017](0017-little-endian-fixed-integers.md), [0021](0021-length-check-in-record-frame.md), [0022](0022-segment-header-and-names.md) | **Changes**: frame gains a 4-byte length CRC; a 24-byte segment header seeds the checksum chain |
| 7.3 Segments | [0022](0022-segment-header-and-names.md), [0023](0023-replay-rules-beyond-the-table.md), [0060](0060-preallocated-log-segments.md) | Header and names; a half-created last segment is deleted; **Changes**: the Raft log fills its segment with zeros 64 KiB ahead of its records, and cuts an older segment to its records before creating the next |
| 7.4 Overwriting a conflicting suffix | [0009](0009-suffix-overwrite-by-append.md) | Overwrite by appending |
| 7.6 Group commit | [0024](0024-group-commit-as-a-task.md), [0060](0060-preallocated-log-segments.md), [0061](0061-remaining-measurements.md) | One flush task in flight; appends during it share the next; **Changes**: records are written over zeros, so `force(false)` has no file length to flush |
| 7.7 When fsync fails | [0025](0025-simulated-disk-crash-model.md) | A failed sync drops the file's unwritten data in simulation |
| 7.8 Reading the log at startup | [0021](0021-length-check-in-record-frame.md), [0023](0023-replay-rules-beyond-the-table.md), [0060](0060-preallocated-log-segments.md) | **Changes**: stricter torn-versus-corrupt rules than the design's table; zeros after the last record of the last segment are kept, not cut off |
| 8 Raft | [0004](0004-raft.md) | Raft and its extensions |
| 8.3–8.4, 8.7 Message rules, elections, CheckQuorum | [0036](0036-election-only-raft-core.md) | Pre-votes never raise a term; when a pre-vote is granted; CheckQuorum windows |
| 8.5–8.6, 8.10 Replication, commit rule, batching | [0040](0040-replication-details.md), [0057](0057-tuning-experiments.md) | Commit index written only with term and vote; apply only what the node's disk holds; lost messages resent at the next heartbeat; a batch counts 16 bytes per entry; **Changes**: the leader pipelines AppendEntries, moving the next index past what it sent |
| 9.2 Sessions | [0010](0010-sessions-inside-engine.md), [0041](0041-client-protocol-and-key-namespace.md), [0042](0042-client-library-and-history-checking.md) | Sessions stored inside the engine; a namespace byte before every key; keys up to 1,023 bytes, values up to 1 MiB − 1 KiB; a stale duplicate changes nothing |
| 9.3–9.4 Reads | [0011](0011-readindex-default.md), [0045](0045-readindex-in-milestone-5.md), [0046](0046-leases-read-modes-and-time-faults.md) | ReadIndex by default; **Changes**: ReadIndex built in milestone 5; how long a lease lasts, from when, and the 10% drift it allows; the mode carried on the wire |
| 9.6 Client library | [0042](0042-client-library-and-history-checking.md) | 500 ms per attempt; the sequence number moves on after an unknown outcome |
| 10 Snapshots | [0012](0012-snapshots-hard-linked-sstables.md), [0048](0048-snapshot-transfer-protocol.md), [0049](0049-log-truncation-by-segment-boundaries.md), [0051](0051-checkpoints-and-atomic-install.md) | Hard-linked SSTable sets; the transfer is one stream, description first, resumed by a byte count, restarted after a follower restart; segments deleted behind marks by recorded boundaries, replay accepts the gap a later mark covers; checkpoint at the flushed index, description file, intent written by rename; **Changes**: the old engine and the intent are deleted only once the mark is durable |
| 11.1 Wire protocol | [0013](0013-hand-written-binary-protocol.md), [0017](0017-little-endian-fixed-integers.md), [0041](0041-client-protocol-and-key-namespace.md), [0052](0052-tcp-transport.md), [0057](0057-tuning-experiments.md) | Hand-written frames, little-endian; client messages and results in `io.tarsdb.common.protocol`; the frame type says handshake or message; only the connecting side sends a handshake, node id 0 for a client; messages and frames encoded once at their exact size |
| 11.2 Transport behaviour | [0052](0052-tcp-transport.md) | One-way connections between nodes, two-way for clients; a virtual thread per reader and writer, messages posted to the event loop; 1,024 messages per peer, oldest dropped; backoff 50 ms to 1 s with jitter |
| 11.4, 11.6 Applied index, settings | [0040](0040-replication-details.md) | Restart commit index is the larger of the recorded and applied ones; `raft.maxBatchBytes` is a setting |
| 11.3–11.6 Data directory, startup, shutdown, settings | [0053](0053-server-process-config-and-client-commands.md) | Properties file, unknown settings refused; the `node.id` format; ports open after recovery; shutdown answers waiting requests and flushes, no step-down |
| 11.7 Command-line tools | [0035](0035-real-runtime-tools-and-benchmarks.md), [0051](0051-checkpoints-and-atomic-install.md), [0053](0053-server-process-config-and-client-commands.md) | `verify`, `dump-sst`, `dump-log` in tars-server, logic beside the formats; `verify` checks every checkpoint against its description; client commands read `tars.conf`; exit 3 for an unknown outcome, 4 for a failed compare-and-set |
| 11.8 Local cluster | [0054](0054-docker-cluster-real-process-tests-and-nightly-job.md) | A Toxiproxy proxy for each ordered pair of nodes; clients reach nodes directly; the image holds the jar built outside Docker |
| 12.2–12.3 Plans, simulated network | [0038](0038-fault-plans-and-calm-phases.md), [0042](0042-client-library-and-history-checking.md), [0044](0044-churn-fault-and-small-batches.md), [0046](0046-leases-read-modes-and-time-faults.md), [0047](0047-minimiser-failure-report-and-sim-command-line.md) | Text fault-plan format; each seed picks a default or data-centre network; clients never cut off; a churn fault; each seed picks a batch limit; pause and clock faults; a leader-following clock fault; the minimiser keeps a change if the same checker fails |
| 12.4 Simulated disk | [0025](0025-simulated-disk-crash-model.md), [0050](0050-snapshot-simulation-disk-faults-and-convergence.md) | The crash model in detail; cluster plans gain fsync failures, install-aimed crashes and log bit flips; a flipped node is lost for good |
| 12.5 Simulated processes and clocks | [0046](0046-leases-read-modes-and-time-faults.md) | A machine's clock survives restarts; timers wait in local time; a pause holds work and runs it in order; well-behaved and wild clocks |
| 12.8 Engine simulator | [0031](0031-planted-flush-bugs-and-sstable-faults.md) | SSTables damaged too; a failure needs an injected fault |
| 12.7 Simulated clients | [0042](0042-client-library-and-history-checking.md), [0046](0046-leases-read-modes-and-time-faults.md) | 3 to 10 clients on 5 to 20 keys (0046 replaces 0042's 3 to 5 on 3); a per-seed mix and read mode; the operation mix; unique values; final reads |
| 12.6, 13.1, 13.3 Calm phases, invariants, liveness | [0038](0038-fault-plans-and-calm-phases.md), [0042](0042-client-library-and-history-checking.md), [0043](0043-invariants-by-prefix-hash.md) | Calm ends at a stable leader; term checks on durable state; checkers see views; calm also waits for clients; logs compared by prefix hash, then by additive hashes over the range a node holds ([0049](0049-log-truncation-by-segment-boundaries.md)); nodes at the same applied index must hold the same data ([0050](0050-snapshot-simulation-disk-faults-and-convergence.md)) |
| 13.2 Linearizability checker | [0014](0014-own-linearizability-checker.md), [0042](0042-client-library-and-history-checking.md), [0054](0054-docker-cluster-real-process-tests-and-nightly-job.md) | Our own checker; **Changes**: cross-checked by a brute-force search in every build, by Porcupine nightly on exported histories; "unknown" fails the run |
| 12.9, 13.6 Running seeds, failure report | [0047](0047-minimiser-failure-report-and-sim-command-line.md) | `tars-sim` commands and jar; the cli package is outside the determinism rules; the report's event window and shrunk operations |
| 13.5 Planted bugs | [0031](0031-planted-flush-bugs-and-sstable-faults.md), [0039](0039-election-bugs-planted-early.md), [0044](0044-churn-fault-and-small-batches.md), [0046](0046-leases-read-modes-and-time-faults.md), [0050](0050-snapshot-simulation-disk-faults-and-convergence.md) | **Changes**: B11 and B12 planted in milestone 2, not 3; B1 and B16 in milestone 4; churn fault added so B2 is found; B7 needs the leader-following clock fault; B13 to B15 need disk faults in cluster plans |
| 14.1 Layers of testing | [0019](0019-build-tooling-versions.md) | JUnit, jqwik, ArchUnit versions |
| 14.3–14.4 Real-process tests, nightly job | [0054](0054-docker-cluster-real-process-tests-and-nightly-job.md) | Tagged tests in tars-server, off by default; a fresh cluster per test; the nightly job skips a night with nothing new and starts from new seeds |
| 14.5 Coverage | [0050](0050-snapshot-simulation-disk-faults-and-convergence.md) | Counters of every snapshot path; the seed sweep fails if one is zero |
| 15.1, 15.7 Benchmark principles, results | [0056](0056-benchmarks-in-two-parts.md), [0058](0058-benchmark-machines.md) | **Changes**: milestone 9 in two parts, results on native Linux in 9b; measured: macOS fsync is a real flush, Docker Desktop's is not; three 2-vCPU Azure machines with a local SSD each, the generator on a follower |
| 15.2–15.3 Benchmark method, engine benchmarks | [0035](0035-real-runtime-tools-and-benchmarks.md), [0055](0055-metrics-dashboard-and-open-loop-load.md), [0061](0061-remaining-measurements.md) | **Changes**: engine benchmarks are closed loop; results only from native Linux; the cluster generator is open loop with HdrHistogram, warm-up discarded |
| 15.4, 15.6 Cluster benchmarks, profiling | [0055](0055-metrics-dashboard-and-open-loop-load.md), [0057](0057-tuning-experiments.md), [0058](0058-benchmark-machines.md), [0059](0059-write-tail-investigation.md), [0061](0061-remaining-measurements.md) | Client sessions on a few event loops; etcd through jetcd with versions pinned; failover by SIGKILL to the first write, timed from when the kill command returns; profiled runs give no latency figures; four tuning experiments on a native three-process cluster; flame graphs from a separate pass; slow writes logged with wall-clock times and lined up with GC logs and sampled counters; group commit can be switched off to measure it; read modes, value sizes and collectors each on a fresh cluster; no five-node cluster within the vCPU quota |
| 15.5 Tuning experiments | [0057](0057-tuning-experiments.md), [0060](0060-preallocated-log-segments.md) | Pipelining, exact-size encoding, ZGC against G1, bloom bits 6/10/14; preallocated log segments on the cloud machines; write-ups in `docs/tuning/` |
| 16.1, 16.3 Logs, health | [0053](0053-server-process-config-and-client-commands.md) | Logback's JSON encoder with node, term and role; `/healthz`, `/readyz`, `/status` over HTTP on the metrics port; `tars status` reads `/status` |
| 16.2, 16.4 Metrics, dashboard | [0055](0055-metrics-dashboard-and-open-loop-load.md) | Hand-written Prometheus text with fixed-bucket histograms; the node's page read on its loop; Prometheus and Grafana as an optional Compose profile; write-stall time not measured |
| 17.1 Milestones | [0031](0031-planted-flush-bugs-and-sstable-faults.md), [0035](0035-real-runtime-tools-and-benchmarks.md), [0039](0039-election-bugs-planted-early.md), [0045](0045-readindex-in-milestone-5.md), [0056](0056-benchmarks-in-two-parts.md), [0062](0062-write-ups-and-one-command-demo.md) | **Changes**: B11 and B12 detection moved earlier; real files and threads built in milestone 3; the first benchmark page waits for Linux; B1 and B16 detection moved earlier; ReadIndex built in milestone 5; milestone 9 split into 9a (Mac) and 9b (Linux); milestone 10's one command is `./demo.sh`, with planted bug B6 |
| 16.6, 16.7 Runbook, postmortems | [0062](0062-write-ups-and-one-command-demo.md) | Six runbook situations with the real metric names; three postmortems; a lost node stays lost without membership changes |
| 17.4 Repository layout | [0016](0016-package-and-group-io-tarsdb.md), [0062](0062-write-ups-and-one-command-demo.md) | Group and package `io.tarsdb`; `demo.sh` at the root, `docs/blog/`, a bug index |
| 17.5 Coding conventions | [0019](0019-build-tooling-versions.md) | Formatter and enforcer settings |
| 18.1 Decisions made | [0001](0001-java-25.md)–[0015](0015-fixed-membership.md) | One record per decision in the design's table |

## By number

| ADR | Decision | Design section | Kind |
| --- | --- | --- | --- |
| [0001](0001-java-25.md) | Java 25 as the language | 2.4, 18.1 | Records |
| [0002](0002-single-threaded-core-behind-env.md) | Single-threaded core behind an Env interface | 5.1–5.5, 18.1 | Records |
| [0003](0003-raft-core-pure-step-function.md) | Raft core as a pure step function returning a Ready batch | 5.6, 18.1 | Records |
| [0004](0004-raft.md) | Raft, with PreVote, CheckQuorum and ReadIndex | 4.8, 8, 18.1 | Records |
| [0005](0005-lsm-tree.md) | An LSM tree as the storage engine | 4.4, 6, 18.1 | Records |
| [0006](0006-leveled-compaction.md) | Leveled compaction | 6.7, 18.1 | Records |
| [0007](0007-raft-log-is-the-wal.md) | The Raft log is the write-ahead log under Raft | 6.4, 18.1 | Records |
| [0008](0008-term-and-vote-in-log-stream.md) | Term and vote stored as records in the Raft log | 7.1–7.2, 18.1 | Records |
| [0009](0009-suffix-overwrite-by-append.md) | Conflicting suffixes overwritten by appending | 7.4, 18.1 | Records |
| [0010](0010-sessions-inside-engine.md) | Client sessions stored inside the engine | 9.2, 18.1 | Records |
| [0011](0011-readindex-default.md) | ReadIndex as the default read path | 9.3–9.4, 18.1 | Records |
| [0012](0012-snapshots-hard-linked-sstables.md) | Snapshots as hard-linked SSTable sets | 10, 18.1 | Records |
| [0013](0013-hand-written-binary-protocol.md) | Hand-written binary wire protocol | 11.1, 18.1 | Records |
| [0014](0014-own-linearizability-checker.md) | Our own linearizability checker | 13.2, 18.1 | Records |
| [0015](0015-fixed-membership.md) | Fixed cluster membership in version 1 | 3.2, 18.1 | Records |
| [0016](0016-package-and-group-io-tarsdb.md) | Package root and Maven group `io.tarsdb` | 5.3, 17.4 | Fills a gap |
| [0017](0017-little-endian-fixed-integers.md) | Fixed-width integers are little-endian | 6.5, 7.2, 11.1 | Fills a gap |
| [0018](0018-strict-determinism-rules.md) | Determinism rules stricter than the design's wording | 5.4 | Changes |
| [0019](0019-build-tooling-versions.md) | Test and build tooling versions | 14.1, 17.5 | Fills a gap |
| [0020](0020-tars-log-module.md) | A separate `tars-log` module, shared by engine and Raft | 5.3, 6.4, 7 | Changes |
| [0021](0021-length-check-in-record-frame.md) | A checksum on the record length | 7.2, 7.8 | Changes |
| [0022](0022-segment-header-and-names.md) | Log segment header and file names | 6.12, 7.2, 7.3 | Fills a gap |
| [0023](0023-replay-rules-beyond-the-table.md) | Replay rules stricter than the design's table | 7.3, 7.8 | Changes |
| [0024](0024-group-commit-as-a-task.md) | Group commit through one in-flight background task | 5.2, 5.7, 7.6 | Fills a gap |
| [0025](0025-simulated-disk-crash-model.md) | The simulated disk's crash model | 4.1, 7.7, 12.4 | Fills a gap |
| [0026](0026-engine-log-numbering-and-dropping.md) | Engine log segments keep their own numbers; flushed ones are dropped | 6.4, 6.8, 6.10, 6.12 | Fills a gap |
| [0027](0027-xxh64-for-bloom-filters.md) | XXH64 is the bloom filter hash | 6.5 | Fills a gap |
| [0028](0028-manifest-format-and-life-cycle.md) | Manifest format, rewritten at every open; one background job | 6.8–6.10, 6.12 | Fills a gap |
| [0029](0029-point-in-time-scans.md) | Scans see the engine as of the moment they begin | 6.1, 6.7 | Fills a gap |
| [0030](0030-sstable-byte-layout.md) | SSTable byte layout details | 6.2, 6.5 | Fills a gap |
| [0031](0031-planted-flush-bugs-and-sstable-faults.md) | B11 and B12 planted in milestone 2; SSTables damaged in simulation | 12.8, 13.5, 17.1 | Changes |
| [0032](0032-compaction-picking.md) | How a compaction is picked, and where its outputs are cut | 6.7 | Fills a gap |
| [0033](0033-scans-pin-their-files.md) | Open scans keep the versions and files they need | 6.1, 6.7, 6.9 | Fills a gap |
| [0034](0034-background-work-and-back-pressure.md) | One background job at a time, flush first; back-pressure as a signal | 5.7, 6.9, 6.11 | Fills a gap |
| [0035](0035-real-runtime-tools-and-benchmarks.md) | Real files, tools and benchmark harness now; results from Linux | 11.7, 15.2, 15.3, 17.1 | Changes |
| [0036](0036-election-only-raft-core.md) | Milestone 4's Raft core: elections, heartbeats, PreVote's term rules | 5.6, 8.3, 8.4, 8.7 | Fills a gap |
| [0037](0037-raft-records-and-node-durability.md) | Raft record layout; promises wait for everything appended so far | 5.6, 7.2 | Fills a gap |
| [0038](0038-fault-plans-and-calm-phases.md) | Text fault plans; calm until a stable leader; per-seed network speed | 12.2, 12.3, 12.6, 13.1, 13.3 | Fills a gap |
| [0039](0039-election-bugs-planted-early.md) | B1 and B16 planted in milestone 4 | 13.5, 17.1 | Changes |
| [0040](0040-replication-details.md) | Commit index persistence, applying only durable entries, flushes by index, resending, batch size | 5.6, 8.5, 8.6, 8.10, 11.4 | Fills a gap |
| [0041](0041-client-protocol-and-key-namespace.md) | Client protocol in tars-common; namespace byte; key and value limits | 5.3, 9.1, 9.2, 11.1 | Fills a gap |
| [0042](0042-client-library-and-history-checking.md) | Client attempt timeout and sequence rules; simulated clients; checker cross-checked in Java | 9.2, 9.6, 12.3, 12.7, 13.2, 13.3 | Changes |
| [0043](0043-invariants-by-prefix-hash.md) | Raft invariants checked with prefix hashes | 13.1 | Records |
| [0044](0044-churn-fault-and-small-batches.md) | A churn fault and one-entry batches, so B2 is found | 12.2, 12.3, 13.5 | Changes |
| [0045](0045-readindex-in-milestone-5.md) | ReadIndex built in milestone 5 | 9.3, 17.1 | Changes |
| [0046](0046-leases-read-modes-and-time-faults.md) | Lease reads with a 10% drift margin; read modes; pause and clock faults; the design's workload | 9.4, 12.3, 12.5, 12.7, 13.5 | Fills a gap |
| [0047](0047-minimiser-failure-report-and-sim-command-line.md) | Minimiser keeps a change if the same checker fails; failure report; simulator command line | 12.2, 12.9, 13.6 | Fills a gap |
| [0048](0048-snapshot-transfer-protocol.md) | The snapshot transfer protocol | 10.4, 10.6, 11.1 | Fills a gap |
| [0049](0049-log-truncation-by-segment-boundaries.md) | Log truncation by segment boundaries, and invariants with a snapshot | 7.8, 10.2, 13.1 | Fills a gap |
| [0050](0050-snapshot-simulation-disk-faults-and-convergence.md) | Snapshots in the cluster simulator: disk faults, lost nodes, convergence, coverage | 12.2, 12.4, 13.1, 13.5, 14.5 | Fills a gap |
| [0051](0051-checkpoints-and-atomic-install.md) | Checkpoints, the description file, and the atomic install | 10.3, 10.5, 11.3, 11.4 | Changes |
| [0052](0052-tcp-transport.md) | The TCP transport: frames, handshake, connections and queues | 11.1, 11.2, 5.4 | Fills a gap |
| [0053](0053-server-process-config-and-client-commands.md) | The server process: configuration, identity, status, shutdown and client commands | 11.3–11.7, 16.1, 16.3, 5.3 | Changes |
| [0054](0054-docker-cluster-real-process-tests-and-nightly-job.md) | The Docker cluster, the real-process tests, and the nightly job | 11.8, 14.3, 14.4, 13.2 | Fills a gap |
| [0055](0055-metrics-dashboard-and-open-loop-load.md) | Metrics without a library, the dashboard, and the open-loop cluster benchmarks | 16.2, 16.4, 15.2, 15.4, 15.6 | Fills a gap |
| [0056](0056-benchmarks-in-two-parts.md) | Milestone 9 in two parts, and what the Mac's fsync really does | 15.1, 15.7, 17.1 | Changes |
| [0057](0057-tuning-experiments.md) | The tuning experiments: pipelined AppendEntries, exact-size encoding, ZGC, bloom bits | 15.5, 15.6, 8.5, 8.10, 4.5, 6.5, 11.1 | Changes |
| [0058](0058-benchmark-machines.md) | The benchmark machines: three small cloud machines, one local SSD each | 15.1, 15.4, 15.7 | Fills a gap |
| [0059](0059-write-tail-investigation.md) | The write tail on the benchmark machines: three disk writes per fsync against a 4,000 IOPS cap | 7.6, 15.4, 15.6 | Records |
| [0060](0060-preallocated-log-segments.md) | Preallocated log segments: write records into zeros, so an fsync need not record a new file length | 7.3, 7.6, 7.8, 15.5 | Changes |
| [0061](0061-remaining-measurements.md) | The rest of design 15.4: group commit off, read modes, value sizes, collectors, one-client engine reads | 15.3, 15.4, 15.7, 5.5, 7.6 | Fills a gap |
| [0062](0062-write-ups-and-one-command-demo.md) | Milestone 10: a one-command demo checked in CI, and where the write-ups live | 17.1, 17.4, 16.6, 16.7 | Fills a gap |
