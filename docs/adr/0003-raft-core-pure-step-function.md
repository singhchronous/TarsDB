# 0003. Raft core as a pure step function returning a Ready batch

- **Status:** accepted
- **Date:** 2026-11-14
- **Design section:** 5.6, 18.1 #3

## Context

Raft code that does its own I/O is hard to test and hides the rule that a node must not announce facts before they are durable.

## Decision

RaftCore.step(input) consumes one input; takeReady() returns records to persist, messages to send after the fsync, messages safe now, entries to apply and reads now safe.

## Alternatives rejected

Raft code that calls the disk and network itself.

## Consequences

The core is testable without any I/O. The sendAfterSync/sendNow split makes the durability rule explicit and checkable.
