# 0042. Client retries, simulated clients and how the history is checked

- **Status:** accepted
- **Date:** 2026-12-17
- **Design section:** 9.2, 9.6, 12.3, 12.7, 13.2, 13.3

## Context

Design 9.6 gives the client's backoff (50 ms to 1 s with jitter) and its 10 s deadline, but no time to wait for one attempt. Design 9.2 says a retry reuses its sequence number; it does not say what the next write uses after a write's outcome was never learned. Design 12.3 cuts links between nodes, but does not say whether clients are cut too. Design 13.2 says the checker is cross-checked against Porcupine.

## Decision

- **One attempt waits 500 ms.** Then the client tries the next node, after backoff. A retry keeps its sequence number.
- **After a write ends without an answer, the next write uses the next sequence number anyway.** A late copy of the lost write is then older than the session's last sequence. The state machine ignores it as a stale duplicate and returns the stored result, which nobody waits for.
- **Partitions cut nodes from nodes, never clients from nodes.** A client can still reach a node the rest of the cluster cannot, which is exactly when a stale read would show. Client messages can still be lost or duplicated.
- **Simulated clients:** 3 to 5 per seed share 3 keys, one operation at a time each. About 40% are gets, 30% puts, 10% deletes and 20% compare-and-sets, with 0 to 100 ms of think time. Every value written is unique.
  - A write that ends without an answer, or with `SessionExpired`, goes into the history as indeterminate. A get without an answer is left out.
  - After the last calm phase, every client reads every key.
- **A calm phase also waits for the clients** (design 13.3): every operation begun before it has finished, and a fresh write and a fresh read have succeeded.
- **The whole history must be linearizable.** "Unknown" (the search ran out of steps) fails the run like a violation.
- **The checker is cross-checked in Java for now:** hand-written histories, plus a property test that compares it with a brute-force search over every order. Comparing with Porcupine waits for the nightly job.

## Alternatives rejected

Porcupine now: a Go toolchain in the build for a check the brute-force comparison already covers on small histories. Cutting clients with their node: hides the stale-read case the checker exists to find.

## Consequences

About 600 operations per seed are checked; 2,000 seeds check over a million.
