# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED -Xlog:gc:file=/home/tars/results/gc-generator-%p.log:time,uptime
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --mix ycsb-b --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1 --out /home/tars/results/tars-ycsb-b.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix ycsb-b (95% reads, 5% updates); 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 2,042 / 5,509 / 7,233 / 7,233 | 1,823 / 5,451 / 8,003 / 23,805 | 0 | 0 | 0 |
| 1,000 | 1,000 | 2,081 / 5,672 / 36,241 / 55,967 | 1,820 / 6,070 / 37,224 / 57,737 | 0 | 0 | 0 |
| 2,000 | 2,000 | 1,979 / 5,877 / 7,786 / 23,216 | 2,203 / 6,074 / 9,977 / 27,000 | 0 | 0 | 0 |
| 4,000 | 4,000 | 1,994 / 6,090 / 26,296 / 47,611 | 2,236 / 6,909 / 38,469 / 51,838 | 0 | 0 | 0 |
| 8,000 | 8,000 | 2,038 / 5,726 / 7,307 / 9,428 | 2,289 / 6,344 / 8,278 / 12,337 | 0 | 0 | 0 |
| 16,000 | 16,000 | 338,165 / 928,514 / 952,631 / 955,777 | 337,641 / 931,135 / 953,679 / 957,874 | 0 | 0 | 0 |
