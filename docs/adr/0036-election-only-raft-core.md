# 0036. Milestone 4's Raft core: elections and heartbeats, with PreVote's term rules spelled out

- **Status:** accepted; its rule that followers refuse entries is replaced by [0045](0045-readindex-in-milestone-5.md)
- **Date:** 2026-12-17
- **Design section:** 5.6, 8.3, 8.4, 8.7

## Context

Milestone 4 builds elections; replication is milestone 5 (design 17.1). The design's `Ready` (5.6) also carries entries to apply and reads now safe, which nothing produces yet. Design 8.3 says a node adopts any higher term it sees, but PreVote (8.4) only works if asking "would you vote for me in term T+1?" does not push anyone to T+1. CheckQuorum (8.7) says a leader steps down if it "has not heard from a majority within an election timeout", without saying how that is measured.

## Decision

- The core does PreVote, voting, CheckQuorum and heartbeats. A new leader appends its no-op to its own log. Heartbeats carry `prevLogIndex = 0`, which every log matches; an `AppendEntries` with entries is refused until milestone 5.
- `Ready` has `toPersist`, `sendAfterSync` and `sendNow`; the other two fields arrive when something fills them.
- A pre-vote request, and a granted pre-vote reply (which echoes the term asked about), never raise a term. A refused pre-vote reply carries the voter's real term, and a higher one is adopted as rule 8.3 says: the asker is genuinely behind.
- A pre-vote is granted only if the asked term is above the voter's, the asker's log is at least as up to date, the voter is not leader, and it has not heard from a leader for at least the minimum election timeout.
- CheckQuorum counts replies in windows of one minimum election timeout. A leader cut off at any point steps down by the end of the next window, so within two timeouts.
- One `HARD_STATE` record per `Ready` carries the latest term and vote, however many times they changed while taking inputs.

## Alternatives rejected

Building replication now: no sessions, client library or linearizability checker yet to test it with. Counting CheckQuorum per peer with timestamps: more state for a guarantee that differs only by one window.

## Consequences

Logs hold only each leader's no-ops in milestone 4, so log matching and the up-to-date rule are exercised only lightly until milestone 5.
