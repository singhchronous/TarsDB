# TarsDB

A linearizable, fault-tolerant key-value database written from scratch in Java 25, with its own LSM-tree
storage engine and Raft replication. Its correctness is checked by **deterministic simulation**: the whole
cluster runs in one process against a simulated network, clock and disk, so every failure replays exactly
from a single seed.

> Status: **milestone 4 of 10** (simulator and elections). A single-node LSM store that survives 10,000
> simulated crashes, and Raft elections (PreVote, CheckQuorum) checked across 2,000 simulated clusters with
> partitions, message loss and crashes: never two leaders in a term, and a leader always emerges once faults
> stop. The engine benchmark harness runs against RocksDB; its first published numbers will come from native
> Linux ([ADR 0035](docs/adr/0035-real-runtime-tools-and-benchmarks.md)). Next: log replication and the state
> machine.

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
  at 6.000s crash 3 restart-after 0.800s
calm
```

During chaos, faults strike; during calm, everything heals and the cluster must settle on one leader within
twenty election timeouts. After every event, a checker looks inside every node at once for the Raft
invariants that elections can break: two leaders in one term, a term going backwards (even across a crash),
two votes in one term, or a vote promised before it is on disk. The test runs 2,000 seeds, replays seeds to
check runs are deterministic, and switches on planted bugs B1 (a vote sent before it is saved) and B16 (every
node waits the same election timeout) to check they are caught.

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
| `tars-common` | Bytes, CRC32C, XXH64, varints, byte reader/writer; the determinism rules | 0 |
| `tars-env` | The `Env` interface: clock, timers, randomness, storage, network, background tasks | 0 |
| `tars-log` | Durable append-only log: checksummed records, segments, group commit, torn-tail recovery | 1 |
| `tars-storage` | LSM storage engine: memtables, SSTables with bloom filters, block and table caches, manifest, scans, compaction, verifier | 1–3 |
| `tars-raft` | Raft core: elections, PreVote, CheckQuorum (4); replication and the Raft log store (5–7) | 4–7 |
| `tars-node` | Raft node and message codec (4); state machine, sessions, event loop (5) | 4–5 |
| `tars-client` | Client library | 5 |
| `tars-env-real` | Real files, event loop and worker threads (3); TCP and clock | 3, 8 |
| `tars-server` | `tars` command-line tools (3); server process | 3, 8 |
| `tars-check` | Raft invariant checker (4); linearizability checker (5) | 4–6 |
| `tars-sim` | Engine simulator (1–3); cluster simulator, simulated network, fault plans (4–7) | 1–7 |
| `tars-bench` | Engine benchmarks against RocksDB (3); cluster benchmarks | 3, 9 |

## Documents

- [`docs/adr/`](docs/adr/): one decision record per design decision; [the index](docs/adr/README.md) maps each
  to the design section it fills in or changes.
- [`docs/bugs/`](docs/bugs/): a write-up of every real bug the simulator found: symptom, seed, timeline, root
  cause, fix, lesson.
- Comments such as `// design 7.8` cite sections of the design document, which is kept outside this repository.
