# 0040. Replication details the design leaves open

- **Status:** accepted
- **Date:** 2026-12-17
- **Design section:** 5.6, 8.5, 8.6, 8.10, 11.4

## Context

Design 8.5 to 8.10 give the replication rules: the follower's checks, the commit rule, batches of up to 1 MiB, applying in order. Several questions are left open. When is the commit index written to disk? May a node apply an entry its own disk does not yet hold? What happens to an `AppendEntries` that is lost? And what does "1 MiB" count?

## Decision

- **The commit index is not written on every change.** It goes out with the term and vote record whenever that is written anyway. On restart the core starts from the larger of the recorded commit index and the state machine's applied index (design 11.4), capped at the log's end. Anything applied was committed, so this is never ahead of the truth.
- **A node applies only entries its own disk holds:** up to the smaller of the commit index and its durable index. Otherwise a crash could leave the state machine ahead of the log that is meant to replay it.
- **Log flushes are reported by index (`LogSynced`).** When a newer leader overwrites a suffix, the durable index is lowered to the overwrite point. A later report for the old suffix is capped, so it cannot vouch for entries the disk no longer holds.
- **A lost `AppendEntries` is not tracked.** Every heartbeat sends the entries from the follower's next index, so whatever was lost goes again within one heartbeat.
- **A batch counts 16 bytes per entry plus the command's bytes.** That is the entry's term and index. Without it, empty no-ops cost nothing and any number of them would share one message.
- **A promise held back until the disk caught up is checked again before it leaves.** A vote whose term has passed, or a success for entries since overwritten, is dropped. Raft treats it as a lost message.

## Alternatives rejected

Writing the commit index on every advance: one more disk write per commit, for a value Raft can always recover. Applying entries straight from memory: a crash could lose log entries that the engine already shows.

## Consequences

After a crash a node may report a commit index below what it had before. The simulator checks that a node's commit index never falls between crashes; committed entries are tracked across crashes separately (ADR 0043). The batch limit is a setting (`raft.maxBatchBytes`, design 11.6), so the simulator can shrink it (ADR 0044).
