# 0022. Segment header and file names

- **Status:** accepted
- **Date:** 2026-12-15
- **Design section:** 6.12, 7.2, 7.3

## Context

Design 7.3 says a new segment is created by "writing its header" but does not define the header. The chained checksum (7.2) needs a starting value for the first record of each segment.

## Decision

A 24-byte header: magic "TARSLOG1" (8 bytes), format version 1 (4), segment id (8), CRC32C of those 20 bytes (4). The first record's checksum chains from the header CRC; since the id is inside it, no two segments start their chains from the same value. Segment ids are consecutive from 1, and files are named by the id padded to six digits plus the owner's suffix, for example engine/000001.wal (design 6.12).

## Alternatives rejected

No header: a stray file in the directory, or a file from another format, could not be recognised. Chain the first record from zero: a record copied from the start of one segment into another would pass its check. Name Raft segments by first entry index now (design 7.3): tars-log does not know about entries; deferred to milestone 5.

## Consequences

A header is checked before any record is read. Six-digit names sort correctly as text until segment 999,999; the code parses the number and sorts numerically anyway.
