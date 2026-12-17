# 0038. Fault plans as text; calm lasts until a stable leader; each seed picks its network speed

- **Status:** accepted
- **Date:** 2026-12-17
- **Design section:** 12.2, 12.3, 12.6, 13.1, 13.3

## Context

Design 12.2 makes the fault plan data that "can be saved as a file", without a format; a later project trains a model to write plans. Design 12.6 says calm lasts until the cluster recovers "within a bounded time", and 13.3 sets that bound at twenty election timeouts. Design 13.1 checks monotonic term "including across restarts", but a node may adopt a term in memory and crash before writing it. The default network latency (12.3) is 1 to 10 ms.

## Decision

- **Format.** Line-based text: `tarsdb-fault-plan 1`, `nodes N`, then `chaos DURATION` phases with one `at TIME FAULT for DURATION` line per fault, and `calm` lines. Times are seconds with three decimals, measured from the start of the phase. Faults: `partition`, `cut A -> B`, `bridge`, `isolate-leader`, `slow A -> B xF`, `loss P`, `crash N restart-after D`. A fault ends with its phase at the latest. Plans parse and format back to themselves exactly.
- **Calm.** Calm heals every link, restarts every crashed node, and turns loss and duplication off. It ends once one leader has been followed by every node, in its term, for one longest election timeout (2 s). If that has not happened 40 s (twenty longest timeouts) into the phase, the run fails the liveness check.
- **Network speed.** Each seed picks the design's default network (1 to 10 ms) or a data-centre one (0.05 to 0.5 ms), half and half. This is design 12.2's "the seed picks the timing parameters".
- **Checks on durable state.** Monotonic term across restarts is checked on the term on disk; while a node runs, its term in memory must never fall and never be behind its disk. Durability before promise is checked as each vote grant leaves the node.
- **Checkers see views.** `tars-check` gets plain views of each node, so it depends only on `tars-common`.

## Alternatives rejected

JSON lines: needs a hand-written parser and reads worse. A fixed-length calm phase: a run would spend most of its time idle. Tightening the liveness bound until B16 is caught on the default network: it would stop being the design's bound.

## Consequences

Over 3,000 seeds, correct code never took more than 2.4 s to settle. With B16 (identical timeouts), the slowest calm took 31 s on the default network and never failed: timers fire on 20 ms ticks, and message delays of 1 to 10 ms push nodes into different ticks. On the data-centre network, nodes stay in step and B16 fails the liveness check in about 1 seed in 400. A run is reproduced by its seed and its plan together.
