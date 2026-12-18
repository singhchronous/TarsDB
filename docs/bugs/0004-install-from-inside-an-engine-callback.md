# 0004. A snapshot install from inside the engine's callback let the old engine compact the new one's files

- **Found:** 2026-12-18, milestone 7, by the cluster simulator
- **Component:** `tars-node`, `RaftNode`; `tars-storage`, `LsmEngine`
- **Severity:** node failure. The follower stopped with "corruption" in a healthy snapshot; with other
  timing the old engine could have deleted or overwritten files of the new one.

## 1. Symptom

`node failure: node 4 stopped: CorruptionException: engine/000040.sst is 277 bytes; the manifest says 2267`,
in 1 of 2,000 seeds.

## 2. Seed and plan

`tars-sim replay --seed 1404`, on the code before the fix. Its plan's third chaos phase pauses node 4 for
4.2 s while it lags, so it catches up by snapshot.

## 3. Timeline

1. Node 4 (the follower) has received and verified a snapshot. Its install waits until its engine has no
   background job.
2. The engine finishes flushing `000041.sst`. In its completion code it marks the job done and tells its
   listener, the node, that the writes are durable.
3. Inside that call the node sees the engine idle and installs: it closes the engine, renames `engine` to
   `engine.old` and `incoming` to `engine`, and opens the new engine.
4. The call returns into the old engine's completion code, which goes on to start its next job: a compaction
   of its level 0, which includes its own `000040.sst` of 2,267 bytes.
5. The compaction opens `engine/000040.sst`. That name is now the leader's 277-byte file in the new engine.
   The size check fails, and the node stops.

## 4. Root cause

Re-entrancy: the node closed the engine while one of the engine's own methods was still on the stack. The
engine's "no background work" was true at the moment it called out, and false a moment later.

## 5. Fix

Two guards (ADR 0051). The node reacts to the engine's flush notice in a separate event, after the engine's
method has returned. And a closed engine starts no job and deletes no file, whatever is still running. With
the fix the seed passes, as do 10,000 seeds.

## 6. Lesson

A callback must not destroy its caller. Either take the callback's news and act later, or make the object
refuse work once closed; doing both costs little.
