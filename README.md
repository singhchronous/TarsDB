# TarsDB

A linearizable, fault-tolerant key-value database written from scratch in Java 25, with its own LSM-tree
storage engine and Raft replication. Its correctness is checked by **deterministic simulation**: the whole
cluster runs in one process against a simulated network, clock and disk, so every failure replays exactly
from a single seed.

> Status: **milestone 3 of 10** (compaction). A single-node LSM store with a write-ahead log, SSTables, leveled
> compaction, back-pressure, and `verify` / `dump-sst` / `dump-log` tools, that survives 10,000 simulated
> crashes against a reference model, hundreds of them in the middle of a flush or a compaction. The benchmark
> harness runs against RocksDB; its first published numbers will come from native Linux
> ([ADR 0035](docs/adr/0035-real-runtime-tools-and-benchmarks.md)). Next: the cluster simulator and elections.

## Build

Needs JDK 25 and Maven 3.9 or later.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)   # macOS; on Linux point JAVA_HOME at your JDK 25
mvn verify                                          # compile (warnings are errors), format check, all tests
mvn spotless:apply                                  # fix formatting
mvn -pl tars-sim test -Dtest=EngineSimulationTest   # just the crash simulation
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
| `tars-raft` | Raft core and Raft log store (on `tars-log`) | 4–7 |
| `tars-node` | State machine, sessions, event loop, message codec | 5 |
| `tars-client` | Client library | 5 |
| `tars-env-real` | Real files, event loop and worker threads (3); TCP and clock | 3, 8 |
| `tars-server` | `tars` command-line tools (3); server process | 3, 8 |
| `tars-check` | Linearizability and invariant checkers | 4–6 |
| `tars-sim` | Deterministic simulator | 1, 4–7 |
| `tars-bench` | Engine benchmarks against RocksDB (3); cluster benchmarks | 3, 9 |

## Documents

- [`docs/adr/`](docs/adr/): one decision record per design decision; [the index](docs/adr/README.md) maps each
  to the design section it fills in or changes.
- [`docs/bugs/`](docs/bugs/): a write-up of every real bug the simulator found: symptom, seed, timeline, root
  cause, fix, lesson.
- Comments such as `// design 7.8` cite sections of the design document, which is kept outside this repository.
