# 0024. Group commit through one in-flight background task

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 5.2, 5.7, 7.6

## Context

Design 7.6 describes a log writer thread that takes every waiting record, writes them with one call and flushes once. Core modules may not create threads (design 5.4); background work goes through env.background(), the TaskRunner.

## Decision

Appends happen on the event loop, which frames each record (so the checksum chain is computed in one place) and queues the bytes. If no flush is running, it hands everything queued to one TaskRunner task, which writes it, flushes, and reports back. Records appended meanwhile wait and share the next flush. Only one flush task runs at a time, so it alone touches the segment files. A segment roll is queued as a step inside the same batch.

## Alternatives rejected

A dedicated writer thread in the log: forbidden in core code and invisible to the simulator. Flush on the event loop: blocks every other event for milliseconds. Several flush tasks at once: two tasks writing one file would need locking, and records could reach the disk out of order.

## Consequences

The simulator controls when each flush runs and finishes, so crashes land between any two steps. The first record after an idle period is flushed alone; batching appears under load. The TaskRunner contract now says a task may write "the log segment that the log's single flush task owns".
