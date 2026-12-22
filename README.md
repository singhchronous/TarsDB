# TarsDB

A linearizable, fault-tolerant key-value database written from scratch in Java 25, with its own LSM-tree
storage engine and Raft replication. Its correctness is checked by **deterministic simulation**: the whole
cluster runs in one process against a simulated network, clock and disk, so every failure replays exactly
from a single seed.

> Status: **milestone 8 of 10** (the real runtime). A single-node LSM store that survives 10,000 simulated crashes,
> and a Raft-replicated store checked across 2,000 simulated clusters with partitions, message loss,
> duplication, crashes, process pauses, clocks that drift or jump, failed fsyncs and flipped bits. Logs are
> truncated, and followers that fall behind catch up by snapshot: the engine's files, sent in chunks and
> installed atomically. Simulated clients write and read through the real client library, by ReadIndex or by
> lease. Over two million client operations are checked linearizable, the Raft invariants hold after every
> event, nodes that applied the same entries hold the same data, and the planted bugs B1 to B9 and B13 to B16
> are each caught. A failing seed comes with a report and a fault plan that can be minimised. The same code
> runs as real processes over TCP: three nodes in Docker survive kill -9 of the leader, rolling restarts, a
> full-cluster crash, a partitioned leader and a slow, lossy network, with every client history checked
> linearizable, and the checker agrees with [Porcupine](https://github.com/anishathalye/porcupine) nightly.
> Next: performance.

## Build

Needs JDK 25 and Maven 3.9 or later.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)   # macOS; on Linux point JAVA_HOME at your JDK 25
mvn verify                                          # compile (warnings are errors), format check, all tests
mvn spotless:apply                                  # fix formatting
mvn -pl tars-sim test -Dtest=EngineSimulationTest   # just the engine crash simulation
mvn -pl tars-sim test -Dtest=ClusterSimulationTest  # just the cluster simulation
```

`mvn package` also builds three runnable jars:

```bash
java -jar tars-server/target/tars.jar server --config node1.conf   # run a node (settings: design 11.6)
java -jar tars-server/target/tars.jar put k v                     # client commands read tars.conf, or --config FILE
java -jar tars-server/target/tars.jar get k
java -jar tars-server/target/tars.jar cas k old new               # or: cas k --absent new
java -jar tars-server/target/tars.jar status                      # each node's role, term and indexes
java -jar tars-server/target/tars.jar verify <data-dir>       # check every checksum; exit 1 on damage
java -jar tars-server/target/tars.jar dump-sst <file.sst>     # an SSTable's properties and entries
java -jar tars-server/target/tars.jar dump-log <dir>          # the records of every log segment
java --enable-native-access=ALL-UNNAMED -jar tars-bench/target/tars-bench.jar engine --keys 1000000 --out report.md
java -jar tars-bench/target/tars-bench.jar cluster --rates 500,1000,2000   # open-loop load on a running cluster
deploy/azure/bench.sh up && deploy/azure/bench.sh run && deploy/azure/bench.sh down   # the published runs, on three cloud machines
```

The simulator's command line (design 12.9):

```bash
java -jar tars-sim/target/tars-sim.jar run --seeds 1..2000           # many seeds, one per core at a time
java -jar tars-sim/target/tars-sim.jar run --seeds 1..3000 --bug B7  # with a planted bug switched on
java -jar tars-sim/target/tars-sim.jar replay --seed 418 --bug B7    # one seed: its failure report
java -jar tars-sim/target/tars-sim.jar replay --seed 418 --trace     # every step of the run
java -jar tars-sim/target/tars-sim.jar minimize --seed 418 --bug B7 --out min.plan
```

Benchmark numbers mean something only on native Linux: on macOS, fsync returns before the data is on disk.

## Running a cluster

[`deploy/`](deploy/) runs three nodes in Docker Compose, with [Toxiproxy](https://github.com/Shopify/toxiproxy)
on every link between them for network faults. Clients reach the nodes on ports 7101 to 7103, and status on
7201 to 7203. Needs Docker.

```bash
deploy/smoke-test.sh                 # build, start the cluster, write and read a key
java -jar tars-server/target/tars.jar --config deploy/tars.conf status
deploy/fault-tests.sh                # the real-process fault tests, about 2 minutes
docker compose -f deploy/compose.yaml down --volumes
```

The fault tests (design 14.3) kill the leader with `kill -9` again and again, restart every node in turn,
crash all three at once, cut the leader off from its peers, and slow and break every link, while five
clients write and read. Every client history must be linearizable, by the same checker the simulator uses.
They run nightly in [GitHub Actions](.github/workflows/nightly.yml), with 10,000 more simulation seeds and the
[Porcupine cross-check](tools/porcupine-check/main.go), on any night main has changed.

## Crash testing

[`EngineSimulation`](tars-sim/src/main/java/io/tarsdb/sim/EngineSimulation.java) runs the storage engine on a
simulated disk that keeps only what a real disk guarantees: synced bytes survive a crash, unsynced bytes
survive only as a random prefix (a torn write, sometimes zero-filled), and a new file's name survives only if
its directory was synced. Each seed applies random writes, reads and ordered scans, crashes at a random disk
operation or time, reopens the engine, and checks the rule: every acknowledged write is present, and the
contents equal a reference map after some prefix of the issued writes. Memtables and levels are tiny, so
flushes and compactions run constantly, data reaches level 4 and deeper, and crashes land in the middle of
both. Some scans stay open across many writes and compactions and must still see the engine as it was when
they began; writes obey the engine's back-pressure. Some runs also fail an fsync, or flip a bit in
a flushed log segment or an SSTable: the engine must detect the damage, never return a wrong answer. A test
runs seeds until 10,000 crashes have passed, replays seeds to check the run is deterministic, and switches on
planted bugs to check they are caught: B10 (a compaction that drops a tombstone too early, so a deleted key
comes back), B11 and B12 (a flush or compaction that breaks the crash-safety ordering rule), B13
and B15 (a log that mistakes corruption for a torn write, or ignores a failed fsync).

## Cluster simulation

[`ClusterSimulation`](tars-sim/src/main/java/io/tarsdb/sim/ClusterSimulation.java) runs a whole cluster of 3 or 5
Raft nodes in one thread, each with its own simulated disk, on a simulated network where every message has
its own latency, and some are lost or delivered twice. A seed generates a
[fault plan](tars-sim/src/main/java/io/tarsdb/sim/FaultPlan.java): plain text that can be saved, edited and
replayed.

```
tarsdb-fault-plan 1
nodes 3
chaos 8.000s
  at 0.731s partition 1 | 2 3 for 2.140s
  at 3.000s isolate-leader for 1.000s
  at 3.500s churn for 2.000s
  at 6.000s crash 3 restart-after 0.800s
  at 6.500s pause 2 for 1.500s
  at 7.000s clock 1 x0.900 for 2.000s
  at 7.200s clock-leader x0.400 for 1.000s
  at 7.500s clock-jump 2 +1.200s
  at 7.600s sync-fail 1 for 1.000s
  at 7.700s crash-install 2 restart-after 0.300s
calm
```

Faults include partitions, one-way cuts, slow links, message loss and crashes. Churn cuts off each new
leader as soon as it wins or as soon as it commits. A node can also freeze (a long garbage-collection pause),
and its clock can run fast or slow, or leap forward; `clock-leader` slows whichever node leads. Disks fail
too: `sync-fail` makes fsyncs fail, `crash-install` crashes a node part-way through its next snapshot install,
and `flip` damages one bit of a node's Raft log, after which a correct node refuses to start.

Half the seeds keep only 4 to 64 entries of log, so lagging followers constantly need snapshots. A snapshot is a
checkpoint of the engine: hard links to its SSTables, a manifest, and a description with every file's size
and checksum. The leader streams it in chunks; a lost chunk is resent and the transfer resumes where the
follower stopped. The follower installs it with an intent record and two renames, so a crash at any step
leaves the old engine or the new one, never neither. `tars-sim run` counts how often each of these paths ran,
and the test fails if any count is zero.

Simulated clients run throughout, through the real client library: 3 to 10 of them on 5 to 20 keys, with a
mix of puts, deletes, compare-and-sets and reads that each seed chooses. They record when each operation
started and ended and what it returned.

Reads come in four modes (design 9.4). READ_INDEX, the default, confirms leadership with a round of
heartbeats before answering. LEASE skips the round while a majority confirmed the leader recently; this is
safe only while clocks drift less than 10%, so the simulator keeps them in that range on lease seeds.
UNSAFE_LOCAL and STALE answer at once and are not linearizable; they exist to show why.

During chaos, faults strike. During calm, everything heals, and within twenty election timeouts the cluster
must have one stable leader, every node must have caught up, and every client must be served again.

After every event, a checker looks inside every node at once for the Raft invariants:

- one leader per term, and one vote per node per term;
- no term or commit index going backwards;
- no vote or acknowledgement promised before it is on disk;
- matching logs, and committed entries never lost by a later leader;
- the same entry applied at each index everywhere, and no snapshot past what was committed.

At the end of each calm phase, nodes that applied the same entries must hold the same data, whether they
applied each entry or installed a snapshot.

At the end, every client reads every key, and a
[linearizability checker](tars-check/src/main/java/io/tarsdb/check/LinearizabilityChecker.java) searches for
one order of all the operations that explains every result.

When a seed fails, its report gives the checker that failed, the configuration, the plan and the events
around the failure. A linearizability failure also lists the few operations that no order can explain. For
example, from B7: a compare-and-set writes a value, a delete removes it, then a lease read on an old,
isolated leader still returns it. The minimiser removes faults one at a time and keeps each removal after
which the same checker still fails.

The test runs 2,000 seeds in parallel, replays seeds to check runs are deterministic, and switches on these
planted bugs to check each is caught:

- B1: a vote sent before it is saved
- B2: an old-term entry committed by counting copies
- B3: a follower that truncates on any shorter message
- B4: success replied before the entries are on disk
- B5: a candidate with an out-of-date log that wins
- B6: reads answered by a leader with no leadership check
- B7: lease reads while clocks drift far more than leases allow
- B8: a read answered before the new leader has committed an entry of its term
- B9: no duplicate check for retried writes
- B13: log damage in the middle of a file taken for a torn tail
- B14: a snapshot installed without the intent record
- B15: a failed fsync ignored
- B16: every node waits the same election timeout

## Determinism rules

The simulator can only replay a failure exactly if the core code makes the same choices every run. So the
core modules (`tars-common`, `tars-env`, `tars-log`, `tars-storage`, `tars-raft`, `tars-node`, `tars-client`) get time,
randomness, disk, network and background work only through the `Env` interface, which the simulator
controls. The build enforces this with [ArchUnit](https://www.archunit.org/) tests: core code that uses any of the
following fails `mvn verify`.

| Banned in core code | Why | Use instead |
|---|---|---|
| `System.nanoTime`, `currentTimeMillis`, `Instant.now()` and other wall clocks | Real time differs every run | `env.clock()` |
| Threads, executors, `java.util.concurrent` (except `TimeUnit`), `synchronized` methods | Thread scheduling is unpredictable | The single-threaded event loop; `env.background()` |
| `Random`, `Math.random`, `UUID.randomUUID` | Unseeded randomness cannot be replayed | `env.random()`, seeded per run |
| Real files, sockets, `System.out`, `getenv` | Outside the simulator's control | `env.storage()`, `env.network()` |
| `HashMap`, `HashSet`, `Set.of`, `Map.of`, hash-building collectors | Iteration order can change between runs | `TreeMap`, `TreeSet`, `LinkedHashMap`, `List.of` |
| `System.identityHashCode`, `Object.hashCode` | Depends on memory layout | Value-based hashes |
| Parallel streams | Run on a shared thread pool in any order | Sequential streams |

The rules are in
[`DeterminismRules.java`](tars-common/src/test/java/io/tarsdb/common/arch/DeterminismRules.java). A self-test
checks that each rule catches a deliberate violation, so a rule that silently stops working fails the build.
[ADR 0018](docs/adr/0018-strict-determinism-rules.md) explains why the rules are stricter than strictly needed.

## Layout

| Module | Contents | Milestone |
|---|---|---|
| `tars-common` | Bytes, CRC32C, XXH64, varints, byte reader/writer; the determinism rules; the client protocol (5) | 0, 5 |
| `tars-env` | The `Env` interface: clock, timers, randomness, storage, network, background tasks | 0 |
| `tars-log` | Durable append-only log: checksummed records, segments, group commit, torn-tail recovery | 1 |
| `tars-storage` | LSM storage engine: memtables, SSTables with bloom filters, block and table caches, manifest, scans, compaction, verifier | 1–3 |
| `tars-raft` | Raft core: elections, PreVote, CheckQuorum (4); replication, commit, ReadIndex (5); snapshots (7) | 4–7 |
| `tars-node` | Raft node and message codec (4); state machine, sessions, event loop (5); checkpoints, snapshot transfer and install, log truncation (7) | 4–7 |
| `tars-client` | Client library: leader discovery, retries with backoff, sessions | 5 |
| `tars-env-real` | Real files, event loop and worker threads (3); TCP frames and connections, clock, timers (8) | 3, 8 |
| `tars-server` | `tars` command-line tools (3), checkpoint verification (7); server process, configuration, status endpoint, client commands, real-process fault tests (8) | 3, 7, 8 |
| `tars-check` | Raft invariant checker (4); linearizability checker (5); history export for Porcupine (8) | 4–8 |
| `tars-sim` | Engine simulator (1–3); cluster simulator, simulated network, fault plans (4); simulated clients (5); clocks, pauses, minimiser, command line (6); disk faults, convergence, coverage counters (7); history export (8) | 1–8 |
| `tars-bench` | Engine benchmarks against RocksDB (3); cluster benchmarks | 3, 9 |

## Documents

- [`docs/adr/`](docs/adr/): one decision record per design decision; [the index](docs/adr/README.md) maps each
  to the design section it fills in or changes.
- [`docs/bugs/`](docs/bugs/): a write-up of every real bug the simulator found: symptom, seed, timeline, root
  cause, fix, lesson.
- [`docs/results/`](docs/results/): the benchmark results on three cloud machines, against etcd and RocksDB.
- [`docs/tuning/`](docs/tuning/): the tuning experiments, each measured before and after, with flame graphs.
- Comments such as `// design 7.8` cite sections of the design document, which is kept outside this repository.
