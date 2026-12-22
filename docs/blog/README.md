# Blog posts

Two longer stories from building TarsDB, written for readers who know what a database is but not
necessarily how consensus or storage engines work.

1. [The bug that only exists at one flush boundary](1-the-bug-at-one-flush-boundary.md): how deterministic
   simulation works, and the two safety bugs it found in one day that ordinary tests would almost never hit.
2. [Three disk writes per fsync](2-three-disk-writes-per-fsync.md): why TarsDB's write p99 jumped sixfold on
   cloud machines, and the counting that traced it to a file's length.
