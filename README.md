# TarsDB

A linearizable, fault-tolerant key-value database written from scratch in Java 25, with its own LSM-tree
storage engine and Raft replication. Its correctness is checked by **deterministic simulation**: the whole
cluster runs in one process against a simulated network, clock and disk, so every failure replays exactly
from a single seed.

> Status: **milestone 5 of 10** (replication and the state machine). A single-node LSM store that survives
> 10,000 simulated crashes, and a Raft-replicated store checked across 2,000 simulated clusters with
> partitions, message loss, duplication and crashes. Simulated clients write and read through the real client
> library (sessions make retried writes exactly-once; reads use ReadIndex). Over a million client operations
> are checked linearizable, the Raft invariants hold after every event, and the planted bugs B1 to B5, B9 and
> B16 are each caught. Next: the other read modes and hardening.

## Build

Needs JDK 25 and Maven 3.9 or later.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)   # macOS; on Linux point JAVA_HOME at your JDK 25
mvn verify                                          # compile (warnings are errors), format check, all tests
mvn spotless:apply                                  # fix formatting
mvn -pl tars-sim test -Dtest=EngineSimulationTest   # just the engine crash simulation
mvn -pl tars-sim test -Dtest=ClusterSimulationTest  # just the cluster simulation
```

`mvn package` also builds two runnable jars:

```bash
java -jar tars-server/target/tars.jar verify <data-dir>       # check every checksum; exit 1 on damage
java -jar tars-server/target/tars.jar dump-sst <file.sst>     # an SSTable's properties and entries
java -jar tars-server/target/tars.jar dump-log <dir>          # the records of every log segment
java --enable-native-access=ALL-UNNAMED -jar tars-bench/target/tars-bench.jar --keys 1000000 --out report.md
```

Benchmark numbers mean something only on native Linux: on macOS, fsync returns before the data is on disk.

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
calm
```

Faults include partitions, one-way cuts, slow links, message loss and crashes. One more, churn, cuts off
each new leader as soon as it wins or as soon as it commits.

Simulated clients run throughout, through the real client library. They put, delete, compare-and-set and
read a few shared keys, and record when each operation started and ended and what it returned.

During chaos, faults strike. During calm, everything heals, and within twenty election timeouts the cluster
must have one stable leader, every node must have caught up, and every client must be served again.

After every event, a checker looks inside every node at once for the Raft invariants:

- one leader per term, and one vote per node per term;
- no term or commit index going backwards;
- no vote or acknowledgement promised before it is on disk;
- matching logs, and committed entries never lost by a later leader;
- the same entry applied at each index everywhere.

At the end, every client reads every key, and a
[linearizability checker](tars-check/src/main/java/io/tarsdb/check/LinearizabilityChecker.java) searches for
one order of all the operations that explains every result.

The test runs 2,000 seeds, replays seeds to check runs are deterministic, and switches on these planted bugs
to check each is caught:

- B1: a vote sent before it is saved
- B2: an old-term entry committed by counting copies
- B3: a follower that truncates on any shorter message
- B4: success replied before the entries are on disk
- B5: a candidate with an out-of-date log that wins
- B9: no duplicate check for retried writes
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
| `tars-node` | Raft node and message codec (4); state machine, sessions, event loop (5) | 4–5 |
| `tars-client` | Client library: leader discovery, retries with backoff, sessions | 5 |
| `tars-env-real` | Real files, event loop and worker threads (3); TCP and clock | 3, 8 |
| `tars-server` | `tars` command-line tools (3); server process | 3, 8 |
| `tars-check` | Raft invariant checker (4); linearizability checker (5) | 4–6 |
| `tars-sim` | Engine simulator (1–3); cluster simulator, simulated network, fault plans (4); simulated clients (5) | 1–7 |
| `tars-bench` | Engine benchmarks against RocksDB (3); cluster benchmarks | 3, 9 |

## Documents

- [`docs/adr/`](docs/adr/): one decision record per design decision; [the index](docs/adr/README.md) maps each
  to the design section it fills in or changes.
- [`docs/bugs/`](docs/bugs/): a write-up of every real bug the simulator found: symptom, seed, timeline, root
  cause, fix, lesson.
- Comments such as `// design 7.8` cite sections of the design document, which is kept outside this repository.
