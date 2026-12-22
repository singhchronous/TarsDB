# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED -Xlog:gc:file=/home/tars/results/gc-generator-%p.log:time,uptime
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --mix write --rates 500,1000,2000,4000,8000,16000 --warmup 5 --duration 20 --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1 --out /home/tars/results/tars-write.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix write; 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs; leader node 1

| offered/s | achieved/s | writes p50 / p99 / p99.9 / max | reads p50 / p99 / p99.9 / max | failed | timed out | unfinished |
|---:|---:|---|---|---:|---:|---:|
| 500 | 500 | 1,994 / 4,341 / 6,627 / 18,694 |  | 0 | 0 | 0 |
| 1,000 | 1,000 | 1,963 / 4,202 / 10,051 / 27,787 |  | 0 | 0 | 0 |
| 2,000 | 2,000 | 1,928 / 4,509 / 32,276 / 50,626 |  | 0 | 0 | 0 |
| 4,000 | 4,000 | 2,031 / 9,797 / 14,540 / 22,986 |  | 0 | 0 | 0 |
| 8,000 | 8,000 | 2,418 / 17,137 / 59,637 / 71,696 |  | 0 | 0 | 0 |
| 16,000 | 16,000 | 752,353 / 1,390,411 / 1,411,383 / 1,415,577 |  | 0 | 0 | 0 |
