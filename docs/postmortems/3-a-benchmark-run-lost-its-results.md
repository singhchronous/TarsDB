# Postmortem 3. A benchmark run hung for an hour, and its results were deleted with the machines

- **Date:** 2026-12-22, milestone 9
- **Impact:** about an hour of three cloud machines (roughly $0.50) and every result of that run. The run was
  repeated after the fixes below, and that repeat was itself saved by one of them.

## What happened

The benchmark scripts create three machines, run a list of suites on them, copy the results back, and delete
the machines, in that order, so that nothing is billed for idle machines. Midway through the run, the load
generator stopped making progress while shutting down after an overloaded measurement. Nothing timed it out,
and the session watching the run waited only for the final line, so no one noticed for about an hour. When the
generator was killed, the suite exited with an error, the script stopped before copying the results back, and
the cleanup step, which ran regardless, deleted the machines with the results on them.

## Timeline

1. **The run starts**: `bench.sh up && bench.sh run <suites>; bench.sh down --yes`.
2. **Group commit off, 8,000 writes a second**: an overloaded measurement by design. The generator writes the
   measurement, then starts closing its client connections.
3. **The close never finishes.** Operations still queued from the overload are started on timers that had
   already been stopped; each fails, and the connection lanes never drain. The process waits forever.
4. **About an hour passes.** The watcher is waiting for the run's last line, not for progress.
5. **The hang is noticed** and the generator killed. Its suite exits with status 143.
6. **`bench.sh run` stops** at the failed suite (`set -e`) before copying the results back.
7. **`bench.sh down` deletes the machines**, with every result still on them.

## Root cause

Three gaps lined up:

- **A shutdown that could hang**: the generator stopped its timers before the work using them had stopped.
- **No limit on a step**: nothing bounded how long one measurement could take.
- **Results kept only where they were about to be deleted**: copying them back depended on every suite
  succeeding, while deletion depended on nothing.

And the run was watched for completion, not for progress, so a stall looked the same as a long run.

## What detected it

A person: "my laptop has been running for an hour doing no work". Detection should not have depended on that.

## What changed

- **The generator** writes its report before closing anything, closes each client lane on that lane's own
  event loop and waits for it before stopping the timers, gives up closing after 10 s, and exits (ADR 0061).
- **Every measurement** on the machines runs under a one-hour limit, and a failed one is logged and skipped,
  not fatal to the suite.
- **`bench.sh run`** runs every suite even if one fails, always copies the results back, and only then reports
  the failure. Deletion can no longer outrun the copy.
- **Long runs are watched for progress**: a watchdog acts after minutes without new output.

The repeat run hit a second shutdown hang in the same overloaded measurement, before the close-on-own-loop fix
existed. This time the measurement's results were already written, the watchdog caught the stall within
minutes, the suite moved on, and nothing was lost.
