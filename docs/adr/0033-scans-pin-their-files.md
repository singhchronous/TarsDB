# 0033. Open scans keep the versions and files they need; inputs are deleted later

- **Status:** accepted
- **Date:** 2026-12-16
- **Design section:** 6.1, 6.7, 6.9

## Context

ADR 0029 made a scan see the engine as of the moment it began. Compaction (design 6.7) both drops older versions of keys and deletes its input files. Either would break a scan that is still open: it would miss a version it should see, or try to read a file that is gone.

## Decision

- Every scan records its snapshot (the last sequence number when it began) and the set of files it reads. The engine keeps a table of open scans; a scan must be closed, which `KvIterator` now requires (it is `AutoCloseable`).
- Compaction keeps an older version of a key unless the next newer version is visible to every open scan, that is, its sequence number is at or below the oldest open snapshot. A tombstone is dropped only on the same condition and if no deeper level could hold the key (design 6.7, step 4).
- Replaced files are deleted only once no open scan reads them, as a separate background task after the manifest edit is durable (design 6.9). A crash before then leaves orphans, which the next open deletes.

## Alternatives rejected

Scans that fail when compaction runs under them: simpler, but a long scan could never finish on a busy engine. Copying a scan's data up front: a scan of a large range would need memory in proportion to the range.

## Consequences

A scan left open stops old versions and old files from being cleaned up, so disk use grows until it is closed. The simulator keeps some scans open across many writes and compactions and checks each against a copy of the model taken when it began.
