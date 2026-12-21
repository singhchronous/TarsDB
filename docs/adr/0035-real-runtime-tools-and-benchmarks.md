# 0035. Real files, tools and the benchmark harness come now; results come from Linux

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 11.7, 15.2, 15.3, 17.1

## Context

Milestone 3 ends when "the first benchmark page" is published (design 17.1), but the real runtime is milestone 8, and the machine used so far is a Mac. On macOS, Java's `force` does not wait for the disk to store the data, so fsync-bound numbers there are not real results. (ADR 0056 measured this later and found the opposite: native macOS flushes; Docker Desktop's VM does not. The rule that results come from Linux stands.)

## Decision

- The parts of the real runtime the engine needs are built now: `RealStorage` (files, directory sync, atomic rename, hard links, lock), a single-thread `EventLoop`, and a `ThreadTaskRunner` with three threads (ADR 0034).
- The offline tools (design 11.7) live in `tars-server` as the `tars` command: `verify`, `dump-sst` and `dump-log`. Their logic lives beside the formats (`EngineVerifier`, `TableDump` in tars-storage; `LogDump` in tars-log), so tests run it on the simulated disk. `verify` reports repairs that recovery would make (a torn tail at the end of the log, orphans) as notes and damage as problems; `dump-log` prints record frames, since the log does not know what its records mean (ADR 0020).
- `tars-bench` runs the design 15.3 workloads against TarsDB and RocksDB with the same settings. It prints the method (machine, Java, flags, command) before any number, and stamps runs off Linux "not a result".
- Engine benchmarks are closed loop: K clients, each with one operation in flight. They measure how fast the engine serves; the open-loop generator of design 15.2, which avoids coordinated omission, comes with the cluster benchmarks.
- The first benchmark page is published once the harness has run on native Linux; milestone 3 is complete without it.

## Alternatives rejected

Publishing Mac numbers with a warning: they would still be read as results. Waiting for milestone 8 to build any of this: the tools and harness are needed to find engine problems now.

## Consequences

`tars-bench` depends on RocksDB's Java binding and HdrHistogram, and `mvn package` builds `tars.jar` and `tars-bench.jar`. The engine counts log bytes, files checked per read and block cache hits and misses, for amplification figures.
