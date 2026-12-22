# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED -Xlog:gc:file=/home/tars/results/gc-generator-%p.log:time,uptime
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --failover 50 --kill ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes -o ConnectTimeout=5 10.42.0.1{node} /home/tars/tarsdb/node.sh tars-kill --restart ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes -o ConnectTimeout=5 10.42.0.1{node} /home/tars/tarsdb/node.sh tars-start {node} --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs --out /home/tars/results/tars-failover.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix write; 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs

| trial | leader killed | failover ms | kill command ms |
|---:|---:|---:|---:|
| 1 | 2 | 1,567 | 276 |
| 2 | 3 | 2,842 | 274 |
| 3 | 1 | 1,518 | 273 |
| 4 | 2 | 2,641 | 272 |
| 5 | 3 | 2,022 | 274 |
| 6 | 1 | 2,063 | 546 |
| 7 | 3 | 1,554 | 278 |
| 8 | 2 | 2,036 | 528 |
| 9 | 1 | 1,516 | 271 |
| 10 | 2 | 1,518 | 277 |
| 11 | 3 | 2,023 | 277 |
| 12 | 1 | 2,020 | 274 |
| 13 | 3 | 1,525 | 270 |
| 14 | 2 | 2,036 | 266 |
| 15 | 3 | 2,026 | 268 |
| 16 | 1 | 2,022 | 272 |
| 17 | 2 | 2,014 | 269 |
| 18 | 3 | 2,022 | 530 |
| 19 | 1 | 1,047 | 272 |
| 20 | 2 | 1,575 | 271 |
| 21 | 1 | 2,043 | 273 |
| 22 | 2 | 1,515 | 275 |
| 23 | 3 | 1,540 | 266 |
| 24 | 1 | 2,019 | 540 |
| 25 | 2 | 2,071 | 272 |
| 26 | 1 | 2,077 | 274 |
| 27 | 3 | 1,558 | 264 |
| 28 | 2 | 2,015 | 275 |
| 29 | 3 | 1,517 | 267 |
| 30 | 1 | 1,516 | 277 |
| 31 | 2 | 1,521 | 267 |
| 32 | 1 | 1,520 | 273 |
| 33 | 2 | 2,019 | 270 |
| 34 | 1 | 2,020 | 274 |
| 35 | 2 | 1,531 | 268 |
| 36 | 1 | 2,019 | 272 |
| 37 | 2 | 2,020 | 303 |
| 38 | 3 | 1,522 | 525 |
| 39 | 2 | 1,512 | 267 |
| 40 | 3 | 2,020 | 271 |
| 41 | 1 | 1,518 | 534 |
| 42 | 2 | 2,054 | 273 |
| 43 | 1 | 1,517 | 293 |
| 44 | 2 | 2,017 | 535 |
| 45 | 1 | 2,065 | 271 |
| 46 | 3 | 1,519 | 268 |
| 47 | 1 | 2,020 | 272 |
| 48 | 2 | 1,514 | 272 |
| 49 | 3 | 1,517 | 269 |
| 50 | 1 | 1,517 | 271 |

Failover over 50 trials, ms: p50 2,014, p99 2,844, max 2,844
