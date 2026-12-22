# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED -Xlog:gc:file=/home/tars/results/gc-generator-%p.log:time,uptime
- command: java -jar tars-bench.jar cluster --target etcd --etcd http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379 --mix read --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1 --out /home/tars/results/etcd-read.md
- system: etcd through jetcd, endpoints http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379, linearizable reads
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix read; 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 |  | 2,105 / 5,144 / 6,983 / 8,454 | 0 | 0 | 0 |
| 1,000 | 1,000 |  | 2,091 / 5,566 / 8,724 / 12,861 | 0 | 0 | 0 |
| 2,000 | 2,000 |  | 3,018 / 6,610 / 11,001 / 14,958 | 0 | 0 | 0 |
| 4,000 | 4,000 |  | 3,452 / 8,683 / 21,905 / 37,093 | 0 | 0 | 0 |
| 8,000 | 8,000 |  | 4,739 / 12,296 / 24,625 / 37,617 | 0 | 0 | 0 |
| 16,000 | 15,998 |  | 4,982,833 / 8,564,768 / 8,740,929 / 10,175,381 | 0 | 48 | 0 |
