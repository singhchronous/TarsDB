# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED -Xlog:gc:file=/home/tars/results/gc-generator-%p.log:time,uptime
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --mix write --value 1024 --rates 500,1000,2000,4000,8000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 2 --out /home/tars/results/value-1024.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix write; 10000 keys of 20 bytes, uniform; values 1024 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 2

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 2,013 / 5,804 / 16,195 / 26,607 |  | 0 | 0 | 0 |
| 1,000 | 1,000 | 1,981 / 5,705 / 19,398 / 38,699 |  | 0 | 0 | 0 |
| 2,000 | 2,000 | 1,952 / 6,029 / 29,343 / 48,988 |  | 0 | 0 | 0 |
| 4,000 | 4,000 | 2,079 / 9,601 / 42,762 / 55,934 |  | 0 | 0 | 0 |
| 8,000 | 8,000 | 2,492 / 25,460 / 46,071 / 54,853 |  | 0 | 0 | 0 |
