# 0020. A separate tars-log module for the shared log

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 5.3, 6.4, 7

## Context

The storage engine's own write-ahead log (design 6.4) uses "the record format of section 7", the Raft log's format. Both need the same framing, chained checksums, segment handling, group commit and torn-tail replay. The module table of design 5.3 lets tars-storage and tars-raft depend only on common and env, so neither can use code that lives in the other.

## Decision

Add a module, tars-log, depending on common and env. tars-storage and tars-raft both depend on it. The log knows nothing about what a record means: a record is a type byte and opaque payload bytes. tars-log is a core module and runs the determinism rules.

## Alternatives rejected

Put the log in tars-storage and let tars-raft depend on it: pulls the whole LSM engine into the Raft module for the sake of one file format. Put it in tars-storage now and move it later: the move happens in milestone 5, under pressure. Keep two copies: duplicates the most crash-sensitive code in the project, and the copies would drift.

## Consequences

The layering becomes common ← env ← log ← {storage, raft}. One implementation is tested once, exhaustively. The Raft log store (milestone 5) adds its record types (ENTRY, HARD_STATE, SNAPSHOT_MARK) on top; it may need segment naming by first entry index (design 7.3), which tars-log does not yet offer.
