# TarsDB engine benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS (Eclipse Adoptium)
- JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED -Xlog:gc:file=/home/tars/results/gc-generator-%p.log:time,uptime
- command: java -jar tars-bench.jar engine --dir /mnt/tarsdb/engine --out /home/tars/results/engine.md
- data directory: /mnt/tarsdb/engine
- keys: 1000000 of 20 bytes; values: 100 random bytes; clients: 16, closed loop; every write synced before it is acknowledged
- settings (both engines): memtable 16777216 B, block 4096 B, block cache 67108864 B, bloom 10 bits/key, no compression, L0 trigger 4, L1 67108864 B, multiplier 10, target file 8388608 B

## TarsDB

| workload | ops/s | write p50 / p99 / p99.9 (µs) | read p50 / p99 / p99.9 (µs) | notes |
|---|---:|---|---|---|
| fillrandom | 11,496 | 590 / 27087 / 42815 |  |  |
| fillseq | 11,530 | 595 / 27199 / 43071 |  |  |
| overwrite | 11,514 | 589 / 27087 / 42879 |  | space amp 0.99 after fillseq |
| (after overwrite) | | | | write amp 3.20, space amp 1.52 |
| reopen, log flushed | | | | 221.0 ms |
| readrandom cold | 80,657 |  | 8 / 23 / 116 | read amp 2.77 files checked, 0.94 blocks per read |
| readrandom warm | 149,388 |  | 4 / 19 / 31 | read amp 2.77 files checked, 0.93 blocks per read |
| readmissing | 436,067 |  | 1 / 8 / 14 | read amp 3.60 files checked, 0.03 blocks per read; filter false positives 0.828% |
| readrandom warm, 1 client | 191,582 |  | 4 / 10 / 21 | read amp 2.77 files checked, 0.93 blocks per read |
| readmissing, 1 client | 619,639 |  | 1 / 6 / 11 | read amp 3.61 files checked, 0.03 blocks per read; filter false positives 0.817% |
| scan | 1,484,858 | | | 1000000 keys in 673.5 ms |
| ycsb 50/50 | 22,976 | 593 / 25583 / 41375 | 7 / 26 / 58 |  |
| ycsb 95/5 | 98,112 | 591 / 22239 / 38623 | 5 / 21 / 30 |  |
| unflushed writes | 11,481 | 586 / 27343 / 43039 |  |  |
| reopen, log replayed | | | | 21.4 ms for 1092 KiB of log |

## RocksDB 11.14.0

| workload | ops/s | write p50 / p99 / p99.9 (µs) | read p50 / p99 / p99.9 (µs) | notes |
|---|---:|---|---|---|
| fillrandom | 11,522 | 822 / 20255 / 36095 |  |  |
| fillseq | 11,548 | 804 / 20767 / 36639 |  |  |
| overwrite | 11,523 | 822 / 20255 / 36223 |  | space amp 0.98 after fillseq |
| (after overwrite) | | | | write amp 2.41, space amp 1.65 |
| reopen, log flushed | | | | 145.2 ms |
| readrandom cold | 183,484 |  | 10 / 29 / 16031 | read amp 1.02 blocks per read |
| readrandom warm | 186,213 |  | 10 / 27 / 16975 | read amp 1.02 blocks per read |
| readmissing | 686,344 |  | 2 / 11 / 10119 | read amp 0.04 blocks per read |
| readrandom warm, 1 client | 161,534 |  | 6 / 14 / 22 | read amp 1.02 blocks per read |
| readmissing, 1 client | 494,245 |  | 1 / 10 / 14 | read amp 0.04 blocks per read |
| scan | 1,880,490 | | | 1000000 keys in 531.8 ms |
| ycsb 50/50 | 22,835 | 912 / 16199 / 32527 | 15 / 80 / 220 |  |
| ycsb 95/5 | 127,897 | 2063 / 4731 / 6067 | 11 / 49 / 984 |  |
| unflushed writes | 11,514 | 826 / 20207 / 35263 |  |  |
| reopen, log replayed | | | | 155.6 ms for 12859 KiB of log |

