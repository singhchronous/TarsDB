# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED
- command: java -jar tars-bench.jar cluster --target etcd --etcd http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379 --mix ycsb-b --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1 --out /home/tars/results/etcd-ycsb-b.md
- system: etcd through jetcd, endpoints http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379, linearizable reads
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix ycsb-b (95% reads, 5% updates); 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 1,627 / 4,583 / 6,766 / 6,766 | 1,247 / 4,644 / 7,757 / 14,032 | 0 | 0 | 0 |
| 1,000 | 1,000 | 1,579 / 4,919 / 10,477 / 10,895 | 1,229 / 4,816 / 8,757 / 14,450 | 0 | 0 | 0 |
| 2,000 | 2,000 | 1,672 / 5,414 / 8,404 / 9,543 | 1,378 / 5,849 / 10,395 / 17,268 | 0 | 0 | 0 |
| 4,000 | 4,000 | 2,441 / 6,787 / 13,565 / 15,794 | 2,553 / 7,872 / 13,959 / 22,970 | 0 | 0 | 0 |
| 8,000 | 8,000 | 3,854 / 11,821 / 24,002 / 34,406 | 4,538 / 13,623 / 27,639 / 47,874 | 0 | 0 | 0 |
| 16,000 | 13,601 | 5,410,652 / 10,192,158 / 10,359,930 / 10,393,485 | 5,498,732 / 10,125,049 / 10,351,542 / 10,418,651 | 0 | 47990 | 0 |
