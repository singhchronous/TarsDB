# 0003. A crash while writing the install-intent record left a node that could never start

- **Found:** 2026-12-18, milestone 7, by the unit test that crashes a snapshot install before every disk
  operation (`SnapshotPiecesTest`)
- **Component:** `tars-node`, `SnapshotInstall.writeIntent`
- **Severity:** availability. A follower crashed in the first moments of a snapshot install refused to start,
  for good, though its data was intact.

## 1. Symptom

`CorruptionException: INSTALL: header is 0 bytes, expected 24` from `SnapshotInstall.recover` at startup.

## 2. Seed and plan

No cluster seed: the unit test found it first. Crash point 2 of the install, on any seed: after `INSTALL`
was created, before its header was written and flushed.

## 3. Timeline

1. Node B has received and verified a snapshot. It creates `INSTALL` (design 10.5, step 1).
2. B crashes before the header and the record are flushed. The disk keeps the file's name, since the data
   directory had been flushed for other reasons, but none of its bytes.
3. B restarts. Recovery sees `INSTALL`, reads it as a record file, finds an empty header, and calls it damage.
4. Damage stops a node (design 7.8), so B never starts again.

## 4. Root cause

The intent record has two states that matter, absent and complete, but a file written in place has a third:
half-written. Recovery could not tell "the install never started" from real damage.

## 5. Fix

Write the record as `INSTALL.tmp`, flush it, then rename it to `INSTALL` and flush the directory (ADR 0051).
`INSTALL` now exists only whole; startup deletes a leftover `INSTALL.tmp`. A record that is present but not
whole is now real damage. The test crashes the install before each of its disk operations and passes.

## 6. Lesson

A file whose existence is the signal must appear atomically: write elsewhere, flush, rename. Crash every step
of a protocol in a unit test before trusting a random crash to find the one that matters.
