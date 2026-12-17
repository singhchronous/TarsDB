# 0039. Election bugs B1 and B16 are planted in milestone 4

- **Status:** accepted
- **Date:** 2026-12-17
- **Design section:** 13.5, 17.1

## Context

Design 17.1 asks for B1 (vote not flushed before replying) to be caught in milestone 5 and B16 (election timeout not randomised) in milestone 6. Both are election bugs, and the checks that catch them (durability before promise, one vote per term, a leader emerging in calm) exist in milestone 4.

## Decision

B1 and B16 are wired into the Raft core now, behind switches that are off by default, and the cluster simulator test requires each to be caught: B1 by durability before promise, B16 by the liveness check.

## Alternatives rejected

Following the design's schedule: the election code would ship untested against the two election bugs the design names.

## Consequences

B1 is caught at the first seed. B16 is caught at seed 1274; it shows only on seeds that drew a data-centre network (ADR 0038), so the test searches up to 3,000 seeds.
