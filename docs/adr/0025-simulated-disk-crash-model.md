# 0025. The simulated disk's crash model

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 4.1, 7.7, 12.4

## Context

Design 12.4 says unflushed bytes survive as a random prefix, cut at any point, and pending directory changes survive up to a random point. Some details are left open: truncation, failed fsync, and when exactly a crash happens.

## Decision

Each file keeps its durable bytes and a list of pending operations (a write at an offset, or a truncation). A crash keeps a random prefix of that list, and the first lost write may survive in part. With a configurable chance, the lost part reads as zeros, as when a file's length reached the disk before its data. Each directory keeps a list of pending name changes and loses a random suffix of it. A failed fsync throws and drops that file's pending operations, so a later successful fsync does not save them, which is the PostgreSQL "fsyncgate" behaviour (design 7.7). A crash can be planned before the N-th disk operation, which lands it between a write and its flush. Handles opened before a crash stop working.

## Alternatives rejected

Crash only between events: every flush task would run to completion, so no write could ever be torn. Keep a random prefix of bytes instead of operations: cannot express truncation or a write after a gap.

## Consequences

Not modelled: writes reaching the disk out of order with holes inside unflushed data, partial sector corruption, and a disk that lies about fsync (excluded by design 3.4). The stretch goal of design 17.3, LazyFS, would validate the model against a real file system.
