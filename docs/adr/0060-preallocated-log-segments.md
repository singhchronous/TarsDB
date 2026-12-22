# 0060. Preallocated log segments: write records into zeros, so an fsync need not record a new file length

- **Status:** accepted
- **Date:** 2026-12-22
- **Design section:** 7.3, 7.6, 7.8, 15.5

## Context

ADR 0059 found the cause of the write tail on the benchmark machines: every append to a log segment grows
the file, so every `force(false)` must also make the new length durable, and ext4 does that through its
journal. That is three disk writes per fsync instead of two, and the machines' local SSD allows 4,000
operations a second, so the log stops at 1,333 fsyncs a second and some fsyncs wait 10–25 ms.

Writing a record over bytes the file already holds changes no length, so `force(false)` (`fdatasync`) has
only the data to write. The space must hold real zeros: space reserved with `fallocate` is marked
"unwritten" on ext4, and the first write into it changes metadata again.

## Decision

- **Preallocation is a log setting**, `LogOptions.preallocateBytes`, off (0) by default. The Raft log turns it
  on at 64 KiB (`RaftNode`). The engine's own write-ahead log, used only when the engine runs alone, keeps it
  off.
- **The writer keeps zeros ahead of the records.** When a flush's records would pass the end of the zeros
  already written, the same flush also writes zeros after the records, up to 64 KiB past them (and no further
  than `segmentBytes`, unless one batch is bigger than that). That one flush pays the journal; the next
  64 KiB of records do not. A new segment gets its header and its first zeros before its first flush.
  Records are written at their position (`Storage.WritableFile.writeAt`), not appended at the end.
- **Why 64 KiB and not the whole 64 MiB segment:** the flush task writes the zeros, and every record waiting
  for that flush waits too. The machines write at most 32 MB a second to that disk, so 64 MiB would hold
  writes for two seconds, and even 1 MiB for some 30 ms. 64 KiB takes about 2 ms, and at 2,000 writes a
  second comes about five times a second, adding about five operations a second.
- **An older segment ends at its last record, as before.** Before a new segment is created, the old one is cut
  to its used length and flushed. So design 7.8's rule is unchanged: damage in an older segment, a zero tail
  included, is corruption.
- **The last segment may end in zeros, and that is normal.** At startup, zeros after the last valid record of
  the last segment are left in place, not cut off, and not reported as a repair; the next record is written
  where the zeros begin. A torn record that left other bytes behind is cut off as before, so a later, shorter
  record can never leave old bytes after it.
- **A half-created last segment** is one whose header is not valid and whose bytes after the header are all
  zero (before: a file no longer than the header). A crash may now make the zeros durable without the header.
  No record was ever in such a file, so deleting it loses nothing (ADR 0023).

## Consequences

- Measured on the benchmark machines ([tuning write-up 4](../tuning/4-preallocated-log.md)): each fsync of the
  log costs 1.01 disk writes instead of 3.00 (the local test in ADR 0059 counted 2 on Docker's
  virtual disk; why that disk counts one more is not known). The leader's fsyncs, stuck at 1,340 a second, now follow the
  load up to about 3,800, near the disk's cap of 4,000, and write p99 at 2,000 writes a second falls from
  28 ms to 5–6 ms. Group commit takes over above that: batches grow instead of fsyncs.
- The log's bytes reach the disk twice, once as zeros and once as records. The disk's write rate is far from
  its limit (about 0.4 MB a second against 32), so this costs little here.
- The simulator checks the new paths: the log tests run with and without preallocation, including the crash
  before every disk operation, and the simulated disk supports writes at a position.
