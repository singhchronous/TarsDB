# 0012. Snapshots as hard-linked SSTable sets

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 10, 18.1 #12

## Context

Followers that fall too far behind need the state machine, not log entries.

## Decision

A checkpoint is hard links to the SSTables of one version plus a small manifest; sent in 1 MiB chunks; installed atomically with an intent record.

## Alternatives rejected

Serialising the whole state to one file: copying and a pause.

## Consequences

No copying and no pause; reuses the engine's own format.
