# 0001. After every log segment was dropped, the log appended to a segment that no longer existed

- **Found:** 2026-12-16, milestone 2, while adding log-segment dropping (ADR 0026)
- **Component:** `tars-log`, `DurableLog`
- **Severity:** availability. No acknowledged write was lost, but the engine could never acknowledge a write
  again: it failed on every restart.

## 1. Symptom

The engine simulator's new check failed: "the engine failed though no fault was injected:
java.io.IOException: no such file: engine/000001.wal". Before that check existed (ADR 0031), the
simulator passed: it treated every engine failure as an injected fsync fault, so the bug showed only as
writes that were never acknowledged.

## 2. Seed and plan

`EngineSimulation.run(4, 10, PlantedBugs.none())` on the code before the fix. The plan has not been
minimised; the minimiser arrives in milestone 4. The unit test
`DurableLogTest.aNewSegmentNeverReusesAnObsoleteNumber` reproduces the bug in a few lines, and was the
first to fail.

## 3. Timeline

1. The memtable fills and is frozen. The log draws a boundary: `startNewSegment()` returns 2, and creating
   segment 2 is queued for the next log flush.
2. The flush job writes the SSTable and records it in the manifest with log number 2. The engine queues the
   deletion of segment 1.
3. The log's flush task deletes segment 1. The crash comes before segment 2 has been created on disk.
4. Restart. The manifest says log number 2. `DurableLog.open(firstNeeded = 2)` finds no segments, so it sets
   "last segment" to 1 and "its size" to 0, meaning that no segment exists.
5. The first write arrives. `append` starts a new segment only if `segmentId == 0`. It is 1, so `append` does
   not start one. The flush task tries to open segment 1 to append to it. That file was deleted in step 3:
   `IOException`.
6. The log stops for good, as design 7.7 requires after a failed flush, and the engine with it. Every
   restart repeats steps 4 to 6.

## 4. Root cause

`DurableLog` used "segment number 0" to mean "no segment exists yet". That held while numbering always
started at 1. Once the log could start at any first-needed segment, "no segment exists" could occur with a
number above 0.

## 5. Fix

"No segment exists" is now `segmentSize == 0`. A real segment always holds at least its 24-byte header, so
this needs no extra state. `append` and `startNewSegment` both test it. With the fix, seed 4 and every other
seed pass.

## 6. Lesson

Do not let a special value of one field (0 for "none") stand for a fact that has its own, more direct
signal; when the range of the field changes, the special value silently stops meaning what it did. And a
checker that excuses a class of failure ("any engine failure is an injected fault") hides every bug in
that class: excuse a failure only when the fault was actually injected.
