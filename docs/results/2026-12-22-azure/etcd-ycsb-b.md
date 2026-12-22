# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED -Xlog:gc:file=/home/tars/results/gc-generator-%p.log:time,uptime
- command: java -jar tars-bench.jar cluster --target etcd --etcd http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379 --mix ycsb-b --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1 --out /home/tars/results/etcd-ycsb-b.md
- system: etcd through jetcd, endpoints http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379, linearizable reads
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix ycsb-b (95% reads, 5% updates); 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 2,502 / 5,513 / 6,864 / 6,864 | 2,154 / 5,148 / 6,795 / 8,486 | 0 | 0 | 0 |
| 1,000 | 1,000 | 2,494 / 4,882 / 8,167 / 8,896 | 2,103 / 5,787 / 9,215 / 21,921 | 0 | 0 | 0 |
| 2,000 | 2,000 | 2,611 / 5,922 / 8,200 / 12,525 | 2,922 / 6,955 / 10,878 / 14,770 | 0 | 0 | 0 |
| 4,000 | 4,000 | 3,051 / 6,991 / 10,772 / 15,974 | 3,524 / 8,470 / 13,819 / 22,298 | 0 | 0 | 0 |
| 8,000 | 8,000 | 4,206 / 14,467 / 63,340 / 76,611 | 4,939 / 17,612 / 62,423 / 87,883 | 0 | 0 | 0 |
| 16,000 | 16,000 | 51,675 / 3,663,724 / 3,764,387 / 5,523,898 | 57,737 / 3,722,444 / 4,030,726 / 5,737,807 | 0 | 0 | 0 |
