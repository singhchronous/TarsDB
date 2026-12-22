# TarsDB engine benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS (Eclipse Adoptium)
- JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED
- command: java -jar tars-bench.jar engine --dir /mnt/tarsdb/engine --out /home/tars/results/engine.md
- data directory: /mnt/tarsdb/engine
- keys: 1000000 of 20 bytes; values: 100 random bytes; clients: 16, closed loop; every write synced before it is acknowledged
- settings (both engines): memtable 16777216 B, block 4096 B, block cache 67108864 B, bloom 10 bits/key, no compression, L0 trigger 4, L1 67108864 B, multiplier 10, target file 8388608 B

## TarsDB

| workload | ops/s | write p50 / p99 / p99.9 (µs) | read p50 / p99 / p99.9 (µs) | notes |
|---|---:|---|---|---|
| fillrandom | 11,480 | 598 / 26863 / 42335 |  |  |
| fillseq | 11,533 | 597 / 27135 / 42847 |  |  |
| overwrite | 11,508 | 596 / 26959 / 42719 |  | space amp 0.99 after fillseq |
| (after overwrite) | | | | write amp 3.20, space amp 1.52 |
| reopen, log flushed | | | | 252.3 ms |
| readrandom cold | 82,553 |  | 9 / 25 / 45 | read amp 2.77 files, 0.94 blocks per read |
| readrandom warm | 159,222 |  | 5 / 13 / 25 | read amp 2.77 files, 0.93 blocks per read |
| readmissing | 206,134 |  | 3 / 16 / 22 | read amp 3.60 files, 0.03 blocks per read; filter false positives 0.828% |
| scan | 1,076,459 | | | 1000000 keys in 929.0 ms |
| ycsb 50/50 | 22,942 | 594 / 25279 / 41471 | 6 / 36 / 73 |  |
| ycsb 95/5 | 93,125 | 573 / 25503 / 38591 | 5 / 22 / 36 |  |
| unflushed writes | 11,328 | 590 / 27583 / 42239 |  |  |
| reopen, log replayed | | | | 19.7 ms for 1093 KiB of log |

## RocksDB 11.14.0

| workload | ops/s | write p50 / p99 / p99.9 (µs) | read p50 / p99 / p99.9 (µs) | notes |
|---|---:|---|---|---|
| fillrandom | 11,523 | 826 / 20127 / 35999 |  |  |
| fillseq | 11,548 | 814 / 20511 / 36351 |  |  |
| overwrite | 11,522 | 825 / 20079 / 36127 |  | space amp 0.98 after fillseq |
| (after overwrite) | | | | write amp 2.41, space amp 1.65 |
| reopen, log flushed | | | | 139.3 ms |
| readrandom cold | 180,302 |  | 10 / 33 / 14423 | read amp 1.02 blocks per read |
| readrandom warm | 190,391 |  | 10 / 25 / 16031 | read amp 1.02 blocks per read |
| readmissing | 612,953 |  | 2 / 11 / 5543 | read amp 0.04 blocks per read |
| scan | 1,838,441 | | | 1000000 keys in 543.9 ms |
| ycsb 50/50 | 22,865 | 927 / 15991 / 31967 | 14 / 76 / 228 |  |
| ycsb 95/5 | 127,112 | 2097 / 4883 / 6331 | 11 / 42 / 891 |  |
| unflushed writes | 11,560 | 827 / 20095 / 34975 |  |  |
| reopen, log replayed | | | | 162.2 ms for 12857 KiB of log |

