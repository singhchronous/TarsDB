# 0050. Snapshots in the cluster simulator: disk faults, lost nodes, convergence and coverage

- **Status:** accepted
- **Date:** 2026-12-18
- **Design section:** 12.2, 12.4, 13.1, 13.5, 14.5

## Context

Milestone 7 is done when lagging followers catch up by snapshot in simulation and planted bugs B13 to B15
are detected (design 17.1). Until now the cluster simulator crashed nodes but never damaged a disk, and
with a 100,000-entry retention window no follower would ever need a snapshot in a run of a few thousand
entries. B13 (log corruption taken for a torn tail) and B15 (an ignored fsync failure) need disk faults; B14
(an install with no intent record) needs a crash in the middle of an install, which a random crash rarely hits.

## Decision

- **Configuration per seed** (design 12.2, stage 1): log segments of 1 to 8 KiB and snapshot chunks of 512
  bytes to 4 KiB. Half the seeds keep only 4 to 64 log entries (*short logs*), so snapshots, truncation and
  segment deletion happen all the time; the other half keep the production retention of 100,000.
- **Three disk faults**, drawn from their own random source and added to the seed's plan, so a seed's other
  faults stay as they were:
  - `sync-fail N for D`: each fsync on node N's disk fails with probability 0.2, dropping what it was to write
    (ADR 0025). A node that stops after an injected failure, as design 7.7 says it must, is restarted after
    200 ms; any other stop is still a failure. When the fault ends the node crashes and restarts, so writes it
    wrongly trusted are lost where a checker can see it.
  - `crash-install N restart-after D`: the next time node N installs a snapshot it crashes before one of its
    next 40 disk operations, picked by the seed: in the install or in the clean-up after it.
  - `flip N restart-after D`: node N crashes, one bit flips in a Raft log segment other than the newest (so
    valid records follow it and it cannot pass for a torn write, design 7.8), and it restarts. A correct node
    refuses to start, and stays down: it is **lost for good**, which is not a failure. Every flip in a plan
    names the same node, since a cluster of three can spare only one.
- **Lost nodes** are left out of the calm-phase checks (stable leader, everyone caught up) and of the final
  convergence.
- **Convergence** (design 13.1, extended): at the end of each calm phase, nodes that have applied the same
  index must hold the same keys and values, compared by a hash over the engine's contents
  (`StateMachine.digest`); after the last one, every running node must apply everything committed and then
  hold the same data. This is what checks that a snapshot's contents equal the entries it replaced.
- **Coverage** (design 14.5): each node counts truncations, segment deletions, checkpoints, snapshots sent,
  chunks resent, restarted transfers, installs, and interrupted installs recovered at startup.
  `tars-sim run` prints the sums; the seed-sweep test fails if any of them is zero.

## Alternatives rejected

- **Flips anywhere, including the newest segment.** A flip in the last record of the newest segment looks
  exactly like a torn write, which a correct node rightly truncates, losing an entry it had acknowledged:
  the simulator would report a correct node as broken.
- **Restarting a flipped node with an empty disk.** That is membership repair, which design 3.2 rules out.
- **Short logs on every seed.** Then planted bug B7 (lease reads under clock skew) was caught once in 10,000
  seeds instead of about once in 2,500. A follower being sent a snapshot gets no AppendEntries or heartbeats
  (design 10.6), so a leader cut off from the others has fewer peers confirming it, and its stale lease runs
  out sooner. Snapshots everywhere make the simulated cluster less like production and hide a lease bug.

## Consequences

B13, B14 and B15 are caught within 300 seeds, as are the earlier bugs. Plans keep format version 1: the new
lines are additions, and old plans read as before.
