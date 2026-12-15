# 0008. Term and vote stored as records in the Raft log stream

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 7.1–7.2, 18.1 #8

## Context

currentTerm and votedFor must be durable before a node votes or asks for votes.

## Decision

HARD_STATE records in the same append-only stream as entries.

## Alternatives rejected

A separate metadata file rewritten with rename: an extra fsync and more file operations to get wrong.

## Consequences

One fsync covers entries and vote.
