# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --mix ycsb-b --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1 --out /home/tars/results/tars-ycsb-b.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix ycsb-b (95% reads, 5% updates); 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 1,914 / 5,263 / 7,835 / 7,835 | 1,470 / 5,623 / 8,380 / 14,819 | 0 | 0 | 0 |
| 1,000 | 1,000 | 1,845 / 5,820 / 13,672 / 18,251 | 1,518 / 5,435 / 10,280 / 23,822 | 0 | 0 | 0 |
| 2,000 | 2,000 | 1,897 / 5,091 / 6,860 / 8,396 | 1,987 / 5,795 / 8,364 / 13,221 | 0 | 0 | 0 |
| 4,000 | 4,000 | 1,910 / 4,968 / 6,873 / 8,970 | 2,068 / 6,066 / 8,560 / 12,615 | 0 | 0 | 0 |
| 8,000 | 8,000 | 1,981 / 6,942 / 36,503 / 45,383 | 2,209 / 7,028 / 37,257 / 47,087 | 0 | 0 | 0 |
| 16,000 | 16,000 | 11,255 / 95,813 / 110,755 / 113,115 | 12,107 / 96,600 / 111,411 / 115,015 | 0 | 0 | 0 |
