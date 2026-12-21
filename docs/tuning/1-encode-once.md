# 1. Encode each message once, at its exact size

**Question:** design 15.6 expects "byte copying in the codec" to be a hot spot. How much does removing the
copies save? **Answer here:** 16% of the leader's allocation, and nothing else measurable.

## The change

Before, sending a message of n bytes allocated about 8n: a `ByteWriter` started at 32 bytes and doubled
(about 2n of growing arrays), `toByteArray` copied it (n), and the frame copied the body into a type-and-body
array (n), then into a writer (n), then out again (n).

After: `MessageCodec.encodedSize` counts exactly the fields `encode` writes (a property test checks the two
agree for random messages), the writer starts at that size, a varint reserves only its own bytes, and
`ByteWriter.finish` hands the full array over without copying. `Frames.encode` writes the frame into one
array and computes the checksum over it in place. That leaves 2n: the body and the frame. Nothing changes
on the wire.

## Results (mean of 3 runs; "before" is experiment 0's "after")

| per request served | before | after |
|---|---:|---:|
| bytes allocated, leader | 7,409 B | 6,249 B (−16%) |
| bytes allocated, all three nodes | 12,720 B | 11,490 B (−10%) |
| processor time, leader | 185 µs | 188 µs |
| garbage collections in 25 s | 4 | 4 |
| write latency p50 / p99, ms | 18.5 / 29.2 | 19.1 / 29.6 |

Processor time and latency moved by less than the run-to-run spread. Once experiment 0 removed the storm,
encoding was no longer large enough to matter: messages are now about one entry each.

**Kept:** it is small, tested, and removes waste that grows with message size (a snapshot chunk or a large
catch-up batch is up to 1 MiB).

## Flame graphs

Before: experiment 0's [after](flames/0-pipelined-alloc.html). After: [CPU](flames/1-encoded-once-cpu.html),
[allocation](flames/1-encoded-once-alloc.html). What is left is ordinary work: client requests (about 30% of
allocation), writing memtables to SSTables (15%), applying entries (12%).
