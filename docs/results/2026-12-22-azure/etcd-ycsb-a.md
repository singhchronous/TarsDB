# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED
- command: java -jar tars-bench.jar cluster --target etcd --etcd http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379 --mix ycsb-a --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1 --out /home/tars/results/etcd-ycsb-a.md
- system: etcd through jetcd, endpoints http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379, linearizable reads
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix ycsb-a (50% reads, 50% updates); 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 1,577 / 5,496 / 7,458 / 9,715 | 1,268 / 5,398 / 8,527 / 11,862 | 0 | 0 | 0 |
| 1,000 | 1,000 | 1,663 / 5,533 / 8,339 / 12,009 | 1,391 / 5,476 / 8,937 / 13,131 | 0 | 0 | 0 |
| 2,000 | 2,000 | 1,965 / 6,926 / 11,747 / 14,860 | 1,679 / 7,352 / 11,386 / 16,580 | 0 | 0 | 0 |
| 4,000 | 4,000 | 3,266 / 10,272 / 22,282 / 52,723 | 3,823 / 12,574 / 26,689 / 58,327 | 0 | 0 | 0 |
| 8,000 | 8,000 | 6,193 / 39,878 / 69,271 / 87,425 | 7,581 / 45,580 / 75,563 / 95,944 | 0 | 0 | 0 |
| 16,000 | 7,710 | 1,903,165 / 11,031,019 / 11,173,625 / 11,198,791 | 1,934,622 / 10,896,801 / 11,173,625 / 11,198,791 | 0 | 165796 | 0 |
