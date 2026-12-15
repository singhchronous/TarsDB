# 0010. Client sessions stored inside the storage engine

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 9.2, 18.1 #10

## Context

Exactly-once writes need a per-client table of last sequence number and response, identical on every node.

## Decision

Sessions live in the engine under a reserved key prefix, written in the same atomic batch as the command's key change.

## Alternatives rejected

A separate in-memory table with its own snapshot code.

## Consequences

Sessions are replicated, snapshotted and recovered for free. Eviction is by log position so every node evicts the same one.
