# Bugs the simulator found

Every real bug the simulators found during development, each in the design's format (13.7): symptom, seed
and plan, timeline, root cause, fix, lesson. None of them is a planted bug: the planted bugs (B1 to B16, design
13.5) are deliberate mistakes behind switches, used to check that the simulators catch what they should.

| # | Bug | Caught by | How rare |
|---|---|---|---|
| [0001](0001-log-appends-to-a-dropped-segment.md) | After every log segment was dropped, the log appended to a segment that no longer existed | engine simulator: a failure with no fault injected | hidden until the check existed |
| [0002](0002-churn-outlives-its-chaos-phase.md) | A churn fault kept cutting off leaders after its chaos phase ended (a simulator bug) | liveness: no recovery in the calm phase | 6 of 3,000 seeds |
| [0003](0003-torn-install-intent-blocks-startup.md) | A crash while writing the install-intent record left a node that could never start | node failure at startup | crash at one exact step |
| [0004](0004-install-from-inside-an-engine-callback.md) | A snapshot install from inside the engine's callback let the old engine compact the new one's files | node failure: an SSTable shorter than its manifest entry | 1 of 2,000 seeds |
| [0005](0005-hard-state-written-before-its-entries.md) | A commit index written before the entries it covers outlived them | state machine safety | 2 of 8,000 seeds |
| [0006](0006-segments-dropped-before-the-hard-state-was-durable.md) | Old log segments were deleted before the hard state that replaced them was durable | monotonic term | 1 of 10,000 seeds |

Four of the six are about **the order of writes against a crash** (0001, 0003, 0005, 0006): what a crash or a
failed flush keeps is a prefix of what was written, and every protocol has to be correct at every prefix.
One is about a callback that destroyed its caller (0004), and one was in the simulator itself (0002).
[Postmortem 1](../postmortems/1-commit-index-outlived-its-entries.md) tells 0005 and 0006 as one incident.
