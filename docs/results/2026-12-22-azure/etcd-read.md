# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED
- command: java -jar tars-bench.jar cluster --target etcd --etcd http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379 --mix read --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1 --out /home/tars/results/etcd-read.md
- system: etcd through jetcd, endpoints http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379, linearizable reads
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix read; 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 |  | 1,263 / 4,923 / 7,831 / 10,354 | 0 | 0 | 0 |
| 1,000 | 1,000 |  | 1,281 / 5,230 / 8,179 / 14,188 | 0 | 0 | 0 |
| 2,000 | 2,000 |  | 1,368 / 5,767 / 10,092 / 14,852 | 0 | 0 | 0 |
| 4,000 | 4,000 |  | 2,379 / 7,917 / 12,951 / 19,546 | 0 | 0 | 0 |
| 8,000 | 8,000 |  | 3,944 / 15,032 / 44,269 / 69,795 | 0 | 0 | 0 |
| 16,000 | 10,531 |  | 1,219,493 / 10,460,594 / 10,636,754 / 10,712,252 | 0 | 109384 | 0 |
