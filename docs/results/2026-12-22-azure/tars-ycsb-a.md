# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED -Xlog:gc:file=/home/tars/results/gc-generator-%p.log:time,uptime
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --mix ycsb-a --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1 --out /home/tars/results/tars-ycsb-a.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix ycsb-a (50% reads, 50% updates); 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 2,011 / 6,193 / 8,404 / 12,763 | 1,838 / 6,008 / 9,297 / 13,221 | 0 | 0 | 0 |
| 1,000 | 1,000 | 2,027 / 6,705 / 35,225 / 59,211 | 1,823 / 6,926 / 44,105 / 59,211 | 0 | 0 | 0 |
| 2,000 | 2,000 | 1,972 / 6,295 / 8,945 / 15,368 | 2,008 / 6,598 / 9,748 / 17,465 | 0 | 0 | 0 |
| 4,000 | 4,000 | 2,032 / 6,086 / 7,839 / 10,493 | 2,320 / 6,676 / 8,511 / 10,248 | 0 | 0 | 0 |
| 8,000 | 8,000 | 2,314 / 9,281 / 38,469 / 46,104 | 2,697 / 10,338 / 39,092 / 47,546 | 0 | 0 | 0 |
| 16,000 | 16,000 | 484,966 / 1,034,420 / 1,063,780 / 1,068,498 | 484,966 / 1,034,944 / 1,064,304 / 1,068,498 | 0 | 0 | 0 |
