# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --mix ycsb-a --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1 --out /home/tars/results/tars-ycsb-a.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix ycsb-a (50% reads, 50% updates); 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 1,866 / 5,414 / 7,929 / 12,189 | 1,499 / 5,267 / 8,830 / 11,624 | 0 | 0 | 0 |
| 1,000 | 1,000 | 1,835 / 5,746 / 22,183 / 44,040 | 1,546 / 5,853 / 28,016 / 42,205 | 0 | 0 | 0 |
| 2,000 | 2,000 | 1,795 / 5,550 / 8,593 / 17,924 | 1,869 / 6,029 / 9,486 / 19,120 | 0 | 0 | 0 |
| 4,000 | 4,000 | 2,252 / 28,033 / 32,030 / 35,651 | 2,768 / 28,114 / 32,948 / 35,880 | 0 | 0 | 0 |
| 8,000 | 8,000 | 6,565 / 32,112 / 36,995 / 45,416 | 7,409 / 33,439 / 38,076 / 46,465 | 0 | 0 | 0 |
| 16,000 | 16,000 | 2,864,709 / 4,919,918 / 4,999,610 / 5,007,998 | 2,866,806 / 4,924,112 / 4,999,610 / 5,007,998 | 0 | 0 | 0 |
