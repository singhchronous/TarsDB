# TarsDB

A linearizable, fault-tolerant key-value database written from scratch in Java 25, with its own LSM-tree
storage engine and Raft replication. Its correctness is checked by **deterministic simulation**: the whole
cluster runs in one process against a simulated network, clock and disk, so every failure replays exactly
from a single seed.

> Status: **milestone 0 of 10** (foundations). Nothing here stores data yet. Next: a durable log and an
> in-memory table, tested against thousands of simulated crashes.

## Build

Needs JDK 25 and Maven 3.9 or later.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)   # macOS; on Linux point JAVA_HOME at your JDK 25
mvn verify                                          # compile (warnings are errors), format check, all tests
mvn spotless:apply                                  # fix formatting
```

## Determinism rules

The simulator can only replay a failure exactly if the core code makes the same choices every run. So the
core modules (`tars-common`, `tars-env`, `tars-storage`, `tars-raft`, `tars-node`, `tars-client`) get time,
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
| `tars-common` | Bytes, CRC32C, varints, byte reader/writer; the determinism rules | 0 |
| `tars-env` | The `Env` interface: clock, timers, randomness, storage, network, background tasks | 0 |
| `tars-storage` | LSM storage engine | 1–3 |
| `tars-raft` | Raft core and Raft log store | 4–7 |
| `tars-node` | State machine, sessions, event loop, message codec | 5 |
| `tars-client` | Client library | 5 |
| `tars-env-real` | Real files, TCP, clock, threads | 8 |
| `tars-server` | Server process and `tars` command-line tools | 8 |
| `tars-check` | Linearizability and invariant checkers | 4–6 |
| `tars-sim` | Deterministic simulator | 1, 4–7 |
| `tars-bench` | Benchmarks | 9 |

## Documents

- [`docs/adr/`](docs/adr/): one decision record per design decision.
- Comments such as `// design 7.8` cite sections of the design document, which is kept outside this repository.
