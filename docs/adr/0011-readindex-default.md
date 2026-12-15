# 0011. ReadIndex as the default read path

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 9.3–9.4, 18.1 #11

## Context

Reads must be linearizable without a disk flush per read.

## Decision

ReadIndex: record commitIndex, confirm leadership with a majority heartbeat round, wait for apply, then read.

## Alternatives rejected

Reads through the log (a flush per read); lease reads (unsafe under clock skew and pauses).

## Consequences

Linearizable without trusting clocks. LEASE, UNSAFE_LOCAL and STALE modes are kept for tests and comparison.
