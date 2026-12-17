# 0046. Lease reads, read modes, time faults and the full workload

- **Status:** accepted
- **Date:** 2026-12-18
- **Design section:** 9.4, 12.3, 12.5, 12.7, 13.5

## Context

Design 9.4 lists four read modes. LEASE is "linearizable only if clocks are well behaved", and planted bug
B7 is "lease reads enabled, with clock skew in the plan". The design leaves three things open: how long a
lease lasts, what "well behaved" means, and which faults the simulator uses to break it. Design 12.5 adds
pauses and clock faults. Design 12.7 asks for 3 to 10 clients on 5 to 20 keys; ADR 0042 used 3 to 5
clients on 3 keys.

## Decision

**Read modes.** A `Get` carries its mode on the wire. The four modes are served as follows:

- READ_INDEX (the default) and LEASE go through the Raft core.
- UNSAFE_LOCAL is answered at once by a leader.
- STALE is answered at once by any node.

The client library sends the mode set in its options.

**The lease.**

- *Who may vote.* A follower that has heard from the leader refuses pre-votes until `electionTicksMin` of
  its own ticks have passed. A node that has just started waits as long before granting one. Before this,
  a fresh node granted at once, and a lease was never safe.
- *When the lease starts.* Every heartbeat round is numbered, and the leader notes when it sent each round.
  The lease starts at the send time of the newest round a majority has echoed.
- *How long it lasts.* `(electionTicksMin − 2) × tick × (1 − d) / (1 + d)`. Two ticks cover counting
  from a tick boundary. The fraction covers a follower's clock running fast by `d` while the leader's runs
  slow by `d`. With `d` = 10% (`RaftOptions.MAX_CLOCK_DRIFT`) and the defaults, the lease is about 785 ms.
- *Using it.* A lease read is answered at the commit index without a round while the lease holds. It falls
  back to ReadIndex when the lease has run out, or before the leader has committed an entry of its own term.

**Time inside the core.** Time enters the core only as the time carried by a `Tick` or `ReadRequest`. The
core's "now" is the latest such time seen, so a lease can only start early, never late. The node turns its
own clock into ticks, catching up on missed ticks up to `electionTicksMax + 1`. That is how a pause or a
clock jump reaches Raft.

**Time faults.** The plan format gains four faults:

- `pause N for D`: the process freezes; everything due meanwhile happens, in order, on resume.
- `clock N xR for D`: the node's clock runs at rate R.
- `clock-leader xR for D`: while it lasts, whichever node believes it leads has its clock at R.
- `clock-jump N +D`: the clock leaps forward.

Plans come with one of two kinds of clock:

- *Well-behaved:* rates from 0.900 to 1.100 and no jumps.
- *Wild:* rates from 0.25 to 4 on a log scale, and jumps.

A `clock-leader` fault in a wild plan only slows a leader's clock (0.25 to 1), and lasts 5 to 20 s.

**Workload.** Each seed picks the following:

- its read mode: half LEASE, half READ_INDEX. B6 forces READ_INDEX and B7 forces LEASE.
- 3 to 10 clients and 5 to 20 keys, as in design 12.7.
- a weight from 1 to 10 for each of the four operations.

LEASE seeds get well-behaved clocks; B7 gives them wild clocks. Seeds without leases always get wild clocks.

**Planted bugs.**

- B6: a leader answers READ_INDEX reads at once.
- B7: lease seeds get wild clocks.
- B8: reads skip the wait for an entry of the leader's own term.

## Alternatives rejected

- *No lease, or a lease equal to the whole election timeout.* The first leaves B7 with nothing to break.
  The second is unsafe with even a little drift. The simulator would rightly fail correct seeds.
- *Lease reads on every seed.* Then the ReadIndex path would be checked less. Half and half checks both.
- *Only node-targeted clock skew.* Measured over 4,000 B7 seeds, it caught one stale read. A stale lease
  read needs the one node that leads to be both slow and cut off. `clock-leader`, in the spirit of
  `isolate-leader` and `churn` (ADR 0044), made B7 about four times more common.
- *A leader skew fixed to the node that led when the fault began.* Leadership moves within a second. The
  skew must follow leadership to matter.

## Consequences

- ADR 0042's 3 to 5 clients on 3 keys is replaced. Runs have more clients and are about twice as slow per seed.
- The `Clock` interface still says Raft's safety never depends on the clock. Lease reads are the stated
  exception: they rely on drift staying under 10%.
- B7 is rarer than the other read bugs, about 1 seed in 1,000. Its test allows 3,000 seeds.
