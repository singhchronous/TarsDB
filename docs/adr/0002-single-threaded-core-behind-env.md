# 0002. Single-threaded core behind an Env interface

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 5.1–5.5, 18.1 #2

## Context

Deterministic simulation needs every source of non-determinism (time, threads, randomness, I/O) under the simulator's control.

## Decision

All core logic runs on one event loop per node and reaches the outside world only through Env, which has a real and a simulated implementation.

## Alternatives rejected

Ordinary multi-threaded code with locks: cannot be replayed from a seed, and brings data races and deadlocks.

## Consequences

No locks in the core. Determinism rules are enforced by ArchUnit and by a run-twice check. Blocking work (fsync, flush, compaction) must be handed to other threads and its result posted back.
