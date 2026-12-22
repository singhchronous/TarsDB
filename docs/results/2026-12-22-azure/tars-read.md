# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --mix read --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1 --out /home/tars/results/tars-read.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix read; 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 |  | 1,486 / 5,144 / 7,630 / 12,222 | 0 | 0 | 0 |
| 1,000 | 1,000 |  | 1,544 / 5,402 / 8,675 / 19,447 | 0 | 0 | 0 |
| 2,000 | 2,000 |  | 1,964 / 5,873 / 14,376 / 28,426 | 0 | 0 | 0 |
| 4,000 | 4,000 |  | 2,035 / 6,131 / 8,626 / 14,090 | 0 | 0 | 0 |
| 8,000 | 8,000 |  | 2,092 / 6,078 / 9,486 / 13,320 | 0 | 0 | 0 |
| 16,000 | 16,000 |  | 2,557 / 22,757 / 32,194 / 38,469 | 0 | 0 | 0 |
