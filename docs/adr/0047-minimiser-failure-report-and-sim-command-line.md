# 0047. Plan minimiser, failure report and the simulator's command line

- **Status:** accepted
- **Date:** 2026-12-18
- **Design section:** 12.2, 12.9, 13.6

## Context

Design 12.2 says a failing plan is minimised by "removing fault events one at a time and re-running,
keeping each removal that still reproduces the failure". It does not say what "the failure" means. Design
13.6 lists what a failure report holds. Design 12.9 names three commands and says seeds run in parallel.
The determinism rules (design 5.4) forbid threads, printing and files in tars-sim.

## Decision

**Same failure means same checker.** Every failure message starts with its checker's name and a colon:

- `linearizability`, `liveness`, and each Raft invariant such as `leader completeness`;
- `node failure` for a node that stopped or sent garbage;
- `simulator` for a run that ran out of events.

A minimised plan must fail the same checker. The node, the index and the time may differ.

**Passes**, repeated until a round changes nothing:

1. drop a chaos phase together with its calm phase;
2. drop one fault, last first;
3. halve a fault's duration, down to 100 ms;
4. end each chaos phase 100 ms after its last fault starts.

The seed is unchanged. Attempts skip the report's replay; the final plan is run once more with the full
report.

**Failure report.** It holds:

- the failure, its checker, the seed and the event number;
- the configuration and the plan;
- a window of events.

The trace records numbered steps: node messages (entries summarised as index ranges), role and term
changes, faults, disk operations labelled by node, and client results.

- For an invariant failure, the window is the last 200 steps, kept in a ring.
- For a linearizability failure, it is a replay of the seed. It covers the second before the last unorderable
  operation began until it ended, at most 1,000 steps. The violation is found only after the run ends.

A linearizability failure also lists a small set of operations that cannot be ordered:

- `LinearizabilityChecker.shrink` drops operations one at a time while the rest still cannot be ordered.
- It never drops a write whose value a remaining operation saw. Otherwise the evidence would shrink to "a
  read saw a value nobody wrote".

**Command line.** `io.tarsdb.sim.cli.TarsSim` provides `run --seeds A..B`, `replay --seed N [--trace]`,
`minimize --seed N [--out FILE]` and `plan --seed N`. Every command takes `--bug`, and `replay` and
`minimize` also take `--plan FILE`. It is packaged as `tars-sim/target/tars-sim.jar`.

- The `cli` package is the one part of tars-sim outside the determinism rules: it prints, reads files and
  runs a thread pool. `SimDeterminismTest` leaves it out by an import option.
- Each simulation still builds everything from its seed and shares nothing, so a seed's result does not
  depend on its thread.
- `ClusterSimulationTest` runs its seeds through the same pool.

**A step budget.** A run that takes more than 10 million steps fails as `simulator`. Under B3, a leader and
a follower can reject each other forever while duplicated messages multiply the exchanges. Seed 55 took
870,000 messages in 15 s and would not have finished. The heaviest of 2,000 correct seeds took 1.74 million
steps. The budget is counted in steps, not wall time, so every machine gets the same result. Bug searches
run one batch of seeds per processor at a time, so they stop soon after the first catch.

## Alternatives rejected

- *Same failure message.* Removing any fault shifts every later event, so almost nothing would be removed.
- *Any failure.* A linearizability bug could shrink into an unrelated liveness timeout.
- *The CLI in its own module.* It would need tars-sim's package-private pieces, or more public API, for no
  gain. One excluded package is narrower than a new module.
- *Keeping every trace step in memory.* Runs have about 100,000 steps. A ring and a replay cost nothing
  when the run passes.

## Consequences

- Minimising often removes little. One removed fault moves every random draw after it, so the same
  interleaving rarely recurs. Seed 418 with B7 went from 12 faults to 10. Design 12.2's "forty faults to
  three or four" needs random streams that do not shift when a fault is removed. That is left for later.
- Each checker message must keep its `name:` prefix; the minimiser and the tests rely on it.
