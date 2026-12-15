# TarsDB

A linearizable, fault-tolerant key-value database written from scratch in Java 25, with its own LSM-tree
storage engine and Raft replication. Its correctness is checked by **deterministic simulation**: the whole
cluster runs in one process against a simulated network, clock and disk, so every failure replays exactly
from a single seed.

> Status: **milestone 0 of 10** (foundations). Nothing here stores data yet. See the
> [build plan](docs/design.pdf) (design section 17) for what comes next.

## Build

Needs JDK 25 and Maven 3.9 or later.

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 25)   # macOS; on Linux point JAVA_HOME at your JDK 25
mvn verify                                          # compile (warnings are errors), format check, all tests
mvn spotless:apply                                  # fix formatting
```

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
