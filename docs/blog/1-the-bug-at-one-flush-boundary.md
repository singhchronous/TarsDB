# The bug that only exists at one flush boundary

*How deterministic simulation found two safety bugs in a Raft-replicated database, and why no ordinary test
would have.*

TarsDB is a key-value database I built from scratch: three or five nodes keep the same data using the Raft
consensus algorithm, each node stores it in its own LSM-tree storage engine, and a client always reads the
latest acknowledged write. The hard part of a system like this is not the happy path. It is what happens
when a machine crashes halfway through writing to disk, while a network partition is healing, while another
node's clock runs fast. Those cases are rare, they depend on timing, and when one goes wrong in a normal test
it usually cannot be reproduced.

This post is about the tool that makes them reproducible, and about two bugs it found.

## Running a whole cluster in one thread

The idea, popularised by FoundationDB, is **deterministic simulation**. Every piece of the database's core
gets time, randomness, the disk and the network through one interface, which TarsDB calls `Env`, and never
any other way. In production `Env` is backed by real files, TCP sockets and the wall clock. In the simulator
it is backed by:

- a **virtual clock** that jumps straight to the next scheduled event, so a minute of cluster time takes
  milliseconds;
- a **simulated network** where every message has its own latency and may be lost, duplicated, or cut off by
  a partition;
- a **simulated disk** that keeps only what a real disk guarantees. Bytes that were fsynced survive a crash.
  Bytes that were written but not fsynced survive only as a random prefix. A new file survives only if its
  directory was fsynced. And an fsync can fail.

All randomness comes from one seeded generator, and everything runs on one thread. So a run is a pure
function of its seed: run seed 2141 twice and you get the same messages in the same order, the same crashes
at the same instruction, the same result. A failure found once can be replayed as often as needed, with a
full trace.

The build enforces the rule. An architecture test fails the build if core code touches `System.nanoTime`, a
thread, `HashMap` (whose iteration order can vary), or a real file. Determinism that depends on discipline
does not survive a hundred commits.

## What a seed does

Each seed builds a cluster of three or five nodes and a **fault plan**, a short plain-text script:

```
tarsdb-fault-plan 1
nodes 3
chaos 10.922s
  at 0.437s clock 2 x1.705 for 1.744s
  at 3.175s partition 1 2 | 3 for 4.651s
  at 5.495s crash 2 restart-after 1.894s
  at 9.488s partition 1 | 2 3 for 3.601s
  at 10.340s churn for 8.477s
calm
```

During the chaos phase faults strike: partitions, crashes, long pauses (like a garbage-collection stall),
clocks that drift or leap, failed fsyncs, flipped bits on disk, and "churn", which cuts off each new leader
as soon as it wins. Meanwhile simulated clients write and read through the real client library. During the
calm phase everything heals, and the cluster must elect a leader and serve every client again.

Two kinds of checker watch:

- **Invariant checks after every event.** The simulator can look inside every node at once, which no real
  test can. After every single message, timer and disk write it checks Raft's rules: at most one leader per
  term, no node's term going backwards, no committed entry ever lost or changed, no vote or acknowledgement
  sent before it is on disk.
- **A linearizability check at the end.** Every client operation was recorded with when it started, when it
  finished and what it returned. The checker searches for one order of all operations, consistent with real
  time, that explains every result. If none exists, some client saw something impossible.

Every push to the repository runs 2,000 seeds; every night runs 10,000 new ones.

How do you know the checkers work? You break the database on purpose. TarsDB has sixteen **planted bugs**
behind switches that are off by default: a vote sent before it is saved, reads served by a leader that never
checks it still leads, a failed fsync ignored. The test suite switches each one on and fails unless the
simulator catches it. If a planted bug ever goes unnoticed, the simulator has a gap.

## Bug one: a promise made before its subject existed

When I added failed fsyncs to the simulator, 2 seeds in 8,000 failed with:

```
state machine safety: node 4 has committed up to 214, but its log differs from what was committed before
```

Replaying seed 2141 gave this sequence. (A node's **hard state** is its current term, its vote, and its
**commit index**: how far into the log it knows entries are safely replicated.)

1. Node 4 led alone for a while and wrote entries 212 to 214, which never reached a majority and so never
   committed.
2. Node 1 became leader of the next term, with different entries at 212 to 215, committed through 214. It sent
   them to node 4.
3. Node 4 accepted them. It handed its log two things to write, in this order: its new hard state (commit
   index 214), then the four new entries.
4. The log's group commit happened to write the hard state in one flush, which succeeded, and the entries in
   the next flush, whose fsync failed. A node whose fsync fails must stop: it can no longer know what is on
   its disk. Node 4 stopped and restarted.
5. On disk: commit index 214, and the *old* entries at 212 to 214. Node 4 now believed entries were committed
   that never were. Had it applied them, its data would have diverged from the cluster's.

The code had put the hard state first on purpose. Recovery reads hard state and entries independently, so the
order seemed not to matter. And for the reader it doesn't. But **durability is ordered**. A log that survives a
crash or a failed fsync holds a prefix of what was written. Each record on disk is a promise that the records
before it are there too, and nothing more. A commit index is a promise about entries, so it has to come after
them.

The fix was one reordering: entries first, then the hard state.

## Bug two: the fix's shadow

The next simulator run, the same day, failed one seed in 10,000:

```
monotonic term: node 3's disk went from term 2 to 0
```

Node 3 was catching up by **snapshot**. TarsDB deletes old log segments once a snapshot mark makes their
entries unnecessary, and that step now wrote the mark and then, after fix one, the hard state. Group commit
flushed the mark on its own. Once the mark was durable, the node deleted every older segment, including the
one holding the only durable copy of its term and vote. The next flush, carrying the new hard state, failed.
The node restarted believing it was in term 0 with no vote cast. A node that forgets its vote can vote twice
in one term, and two leaders in one term is the failure Raft exists to prevent.

Before fix one, the hard state had always been flushed no later than the mark, which hid a rule nobody had
written down: deleting a file deletes everything in it, not just the thing the deletion is about. The fix:
old segments are deleted only once the whole batch that made them unnecessary is durable.

## Why ordinary tests would not have found these

Each bug needs a failed fsync at one exact flush boundary, in the middle of a specific Raft exchange, on a node
that had just fallen behind. A unit test only finds that if its author already suspects it. An integration
test on real machines might hit it once a year, with no way to see why. The simulator ran thousands of
combinations, caught each bug at the event where an invariant broke, and replayed it from a number.

Both bugs taught the same lesson, which now shapes every change to how TarsDB writes to disk: when a change
reorders or rewrites what reaches the disk, list what relied on the old order, and crash at every disk
operation in a test rather than trusting chance to find the one that matters.

## Try it

```bash
git clone https://github.com/singhchronous/TarsDB && cd TarsDB && ./demo.sh
```

It builds the simulator, runs 300 simulated clusters that must all pass, then switches on a planted bug
(reads served by a leader that never checks it still leads) and shows the seeds that catch it. In one of
them, a client wrote a key, a later write replaced it, and a read after both returned the first value,
answered by an old leader cut off from the rest of the cluster.

All six bugs the simulator found during development are written up in
[docs/bugs](../bugs/README.md), each with its seed, timeline, root cause, fix and lesson.
