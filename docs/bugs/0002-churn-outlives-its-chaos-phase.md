# 0002. A churn fault kept cutting off leaders after its chaos phase ended

- **Found:** 2026-12-17, milestone 5, while adding the churn fault (ADR 0044)
- **Component:** `tars-sim`, `ClusterSimulation`
- **Severity:** simulator only. The database was correct, but the simulator reported false liveness failures,
  and a calm phase was no longer calm.

## 1. Symptom

The liveness check failed on the correct code, in 6 of 3,000 seeds. One example: "the cluster did not recover
40.000s into a calm phase (no stable leader, no fresh write and read)". Each failing seed showed a leader
with followers in its own term that did not know who led.

## 2. Seed and plan

`ClusterSimulation.run(823, PlantedBugs.none())`, also seeds 1849 and 1905, on the code before the fix.
Each plan has a `churn` fault that is still running when its chaos phase ends. The plan has not been
minimised.

## 3. Timeline

1. A chaos phase starts a `churn for 12.000s` fault. Applying it raises the `churning` count to 1 and schedules
   a step, 12 s later, to lower it again.
2. The chaos phase ends after 8 s, before the churn fault does.
3. Calm begins. It cancels every pending fault step and heals every link (design 12.6). The step that would
   lower `churning` is one of the steps cancelled, so the count stays at 1.
4. A leader is elected. After each event the simulator still sees `churning > 0` and cuts the new leader
   off from the others.
5. Each later leader is cut off the same way, so no leader stays stable for 2 s. After 40 s the liveness
   check fails.

## 4. Root cause

A churn fault's state lives in two places: a counter, and the scheduled step that undoes it. Calm cleared
the faults it knew how to undo directly (links, loss, duplication) and cancelled every pending step. The
counter could only be undone by one of those cancelled steps.

## 5. Fix

Calm also sets `churning` to 0 when it cancels the pending steps. With the fix, all 5,000 seeds pass.

## 6. Lesson

When cancelling scheduled work is how you reset, every piece of state that only that work would undo needs
a reset of its own. Calm should reset every fault from one list, so a new kind of fault cannot be
forgotten.
