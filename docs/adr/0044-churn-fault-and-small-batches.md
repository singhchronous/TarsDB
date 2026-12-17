# 0044. A churn fault and one-entry batches, so B2 can be found

- **Status:** accepted
- **Date:** 2026-12-17
- **Design section:** 12.2, 12.3, 13.5

## Context

B2 (a leader commits an old-term entry by counting copies, design 8.6) went unfound in 6,000 seeds. It does harm only in the sequence of the Raft paper's Figure 8, which needs three leaders in a row:

1. A leader's entry reaches no majority.
2. A second leader writes a different entry at the same index, and is cut off at once.
3. The first comes back and copies its old entry to a majority before its own no-op. It commits the entry (the bug), and is cut off.
4. The second comes back, wins, and overwrites the committed entry.

None of the existing faults lines this up. Also, with 1 MiB batches, the old entry and the no-op always travel together. Design 13.5 says an unfound bug means the simulator has a gap: add a fault type.

## Decision

- **A new fault, `churn for D`.** While it lasts, every node that becomes leader is cut off from every other node for 0.2 to 5 s. For each term the seed decides when:
  - at once, before its first messages arrive; or
  - the moment its commit index first moves.

  Churn faults last 5 to 20 s, and make up 2 of every 12 faults generated.
- **Each seed picks a batch limit:** the default 1 MiB, or one entry per message. With one entry per message, old entries reach followers ahead of a new leader's no-op.

## Alternatives rejected

A hand-written plan that replays Figure 8: it would prove that this one schedule is caught, not that the simulator finds the bug on its own.

## Consequences

B2 is found at seed 869 (about 1 in 670 seeds), the hardest of the planted bugs. A 2,000-seed batch finds it about 95% of the time. The correct code passes 5,000 seeds with churn on.
