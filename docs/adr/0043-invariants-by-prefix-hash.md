# 0043. Raft invariants are checked with prefix hashes

- **Status:** accepted
- **Date:** 2026-12-17
- **Design section:** 13.1

## Context

Design 13.1 checks the invariants after every event. Log matching, leader completeness, append-only leaders and state machine safety all compare logs. Compared entry by entry, a seed with thousands of entries and millions of events would spend nearly all its time comparing.

## Decision

- Each node keeps a running hash of its log: the hash at index i mixes the hash at i − 1 with entry i's term and command. Two logs agree up to i exactly when their hashes at i agree, up to a 64-bit collision. Each comparison costs O(1).
- Log matching checks each pair of nodes at the highest index where both have the same term. A pair whose logs have not changed since the last check is skipped.
- Committed entries are recorded as (index → term and hash) when first seen committed. Every later leader, and every node's committed prefix, must agree with them.
- Applied entries are reported by the node as it applies them. Each index must be applied with the same term and command everywhere.

## Alternatives rejected

Comparing whole logs: correct, but slow enough to cut the seed count by an order of magnitude.

## Consequences

The hash is test machinery inside the core's state, never written to disk or sent.
