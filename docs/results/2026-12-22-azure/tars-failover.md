# TarsDB cluster benchmarks

- date: 2026-12-22
- machine: Linux 7.0.0-1020-azure (amd64), 2 CPUs
- processor: AMD EPYC 7763 64-Core Processor
- Java: OpenJDK 64-Bit Server VM 25.0.5.1+2-LTS
- generator JVM flags: -Xmx2g --enable-native-access=ALL-UNNAMED
- command: java -jar tars-bench.jar cluster --target tars --config /home/tars/tarsdb/client.conf --failover 20 --kill ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes -o ConnectTimeout=5 10.42.0.1{node} /home/tars/tarsdb/node.sh tars-kill --restart ssh -o StrictHostKeyChecking=accept-new -o BatchMode=yes -o ConnectTimeout=5 10.42.0.1{node} /home/tars/tarsdb/node.sh tars-start {node} --note Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs --out /home/tars/results/tars-failover.md
- system: TarsDB, 64 client sessions on 4 event loops, reads by READ_INDEX
- load: open loop (design 15.2): fixed rate, each operation timed from when it was due; mix write; 10000 keys of 20 bytes, uniform; values 100 random bytes
- every write is on disk on a majority before it is acknowledged; latencies in microseconds
- setup: Azure indiasouthcentral: nodes 1 and 2 Standard_D2as_v4, node 3 Standard_E2as_v4, 2 vCPUs each, each with its own local SSD; generator on node 3, a follower, sharing its 2 vCPUs

| trial | leader killed | failover ms | kill command ms |
|---:|---:|---:|---:|
| 1 | 2 | 1,101 | 274 |
| 2 | 3 | 2,853 | 265 |
| 3 | 1 | 2,017 | 521 |
| 4 | 2 | 2,068 | 522 |
| 5 | 1 | 1,525 | 267 |
| 6 | 3 | 2,022 | 528 |
| 7 | 2 | 1,535 | 271 |
| 8 | 3 | 1,538 | 265 |
| 9 | 1 | 1,519 | 270 |
| 10 | 2 | 2,019 | 263 |
| 11 | 3 | 2,017 | 265 |
| 12 | 1 | 2,071 | 264 |
| 13 | 3 | 1,572 | 270 |
| 14 | 2 | 1,516 | 268 |
| 15 | 3 | 1,566 | 273 |
| 16 | 2 | 2,019 | 273 |
| 17 | 3 | 1,566 | 269 |
| 18 | 2 | 2,066 | 271 |
| 19 | 1 | 1,582 | 264 |
| 20 | 3 | 2,022 | 274 |

Failover over 20 trials, ms: p50 1,583, p99 2,854, max 2,854
