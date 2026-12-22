# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --mix write --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1 --out /home/tars/results/tars-write.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix write; 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 1,340 / 4,775 / 7,761 / 21,544 |  | 0 | 0 | 0 |
| 1,000 | 1,000 | 1,235 / 4,870 / 13,746 / 32,309 |  | 0 | 0 | 0 |
| 2,000 | 2,000 | 1,844 / 27,213 / 31,703 / 41,779 |  | 0 | 0 | 0 |
| 4,000 | 4,000 | 3,327 / 33,308 / 56,655 / 74,317 |  | 0 | 0 | 0 |
| 8,000 | 8,000 | 2,826 / 28,688 / 50,462 / 63,602 |  | 0 | 0 | 0 |
| 16,000 | 16,000 | 2,919,235 / 4,882,169 / 4,898,947 / 4,907,335 |  | 0 | 0 | 0 |
