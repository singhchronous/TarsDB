# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED -Xlog:gc:file=/home/tars/results/gc-generator-%p.log:time,uptime
- command: java -jar tars-bench.jar cluster --target etcd --etcd http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379 --mix ycsb-a --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1 --out /home/tars/results/etcd-ycsb-a.md
- system: etcd through jetcd, endpoints http://10.42.0.11:2379,http://10.42.0.12:2379,http://10.42.0.13:2379, linearizable reads
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix ycsb-a (50% reads, 50% updates); 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader etcd1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 2,455 / 5,500 / 7,864 / 17,104 | 2,250 / 5,050 / 8,097 / 13,983 | 0 | 0 | 0 |
| 1,000 | 1,000 | 2,531 / 5,750 / 7,700 / 12,828 | 2,277 / 5,373 / 8,331 / 18,169 | 0 | 0 | 0 |
| 2,000 | 2,000 | 2,684 / 6,451 / 10,559 / 24,543 | 2,631 / 6,991 / 11,370 / 18,661 | 0 | 0 | 0 |
| 4,000 | 4,000 | 3,543 / 9,871 / 26,574 / 41,058 | 4,143 / 11,468 / 29,704 / 47,841 | 0 | 0 | 0 |
| 8,000 | 8,000 | 6,148 / 47,251 / 155,451 / 190,709 | 7,299 / 51,118 / 170,524 / 230,686 | 0 | 0 | 0 |
| 16,000 | 5,581 | 3,533,701 / 9,890,168 / 10,150,215 / 10,183,770 | 3,628,072 / 9,915,334 / 10,141,827 / 10,183,770 | 0 | 208375 | 0 |
