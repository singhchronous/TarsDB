# 0007. The Raft log is the write-ahead log

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 6.4, 18.1 #7

## Context

Both the engine and Raft want a durable log of every command.

## Decision

Under Raft the engine's own log is switched off; after a restart the node re-applies Raft entries after the engine's flushed sequence.

## Alternatives rejected

Two logs: doubles the disk writes for no benefit.

## Consequences

Half the disk writes and one source of truth for recovery. The engine's sequence number must equal a Raft log index, so every applied entry updates a reserved last-applied key (design 11.4).
