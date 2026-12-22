# Postmortems

Incidents from development, written up without blame (design 16.7): what happened, the timeline, the root
cause, what detected it, and what was changed so that it cannot recur or would be caught sooner. "Without
blame" means the question is always which part of the system let the mistake through, never who made it.

| # | Incident | Kind | Detected by |
|---|---|---|---|
| [1](1-commit-index-outlived-its-entries.md) | A fix for one durability bug exposed a second, found by the next simulation run the same day | consensus safety | the cluster simulator's invariant checker |
| [2](2-write-tail-on-the-cloud-machines.md) | Write p99 jumped from 5 ms to 28 ms at 2,000 writes a second on the benchmark machines | performance collapse | comparing against etcd on the same machines |
| [3](3-a-benchmark-run-lost-its-results.md) | A cloud benchmark run hung for an hour and its results were deleted with the machines | tooling, cost | a person noticing the laptop had done nothing for an hour |
