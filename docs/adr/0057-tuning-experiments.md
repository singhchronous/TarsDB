# 0057. The tuning experiments: pipelined AppendEntries, exact-size encoding, ZGC, bloom bits

- **Status:** accepted
- **Date:** 2026-12-22
- **Design section:** 15.5, 15.6, 8.5, 8.10, 4.5, 6.5, 11.1

## Context

Design 15.5 asks for tuning experiments that each change one thing, are measured before and after, and are
written up whether or not they helped; 15.6 asks for a before-and-after flame graph in each write-up, and
17.1 for at least three write-ups. The first profile (ADR 0055) chose them: 86% of the leader's allocation
was byte arrays from sending messages to followers. A closer look found the cause: the leader advanced a
follower's next index only when the follower acknowledged, so every proposal re-sent all unacknowledged
entries to every follower, and every reply that left a follower behind re-sent them again. At 1,500
requests a second the leader sent 249 frames and 332 KB per request and allocated 2.6 MB per request.

## Decision

- **Four experiments, in this order**, each measured against the one before:
  1. Pipelined AppendEntries (design 15.5's own list): after sending entries, the leader moves the
     follower's next index past them. A success never moves it back; a rejection moves it back as before.
     The next index is only where to send from: safety rests on the follower's log-matching check (design
     8.5) and on commit counting only acknowledged entries, so a wrong guess costs a rejection, never a
     wrong commit. A lost message is repaired by the next one, which then arrives with a gap and is
     rejected; when nothing else is sent, the heartbeat does it. A follower cut off while entries were sent
     to it now needs one rejected heartbeat before the leader learns it needs a snapshot.
  2. Encode each message once, at its exact size (outside the design's list; 15.6 predicts "byte copying in
     the codec"): `MessageCodec.encodedSize` counts the fields `encode` writes, `ByteWriter.finish` hands
     over a full array without copying, a varint reserves only its own bytes, and a frame is one array
     written in place with the checksum computed over it.
  3. ZGC against the default G1 collector (design 15.5), by JVM flag only.
  4. Bloom filter at 6, 10 and 14 bits per key (design 15.5): `LsmEngine.Options.bloomBitsPerKey`, 10 by
     default, with `bitsPerKey × ln 2` probes rounded (4, 7, 10). The probe count is already stored in each
     filter, so files of different settings are read side by side and the file format does not change.
- **How a cluster experiment is measured** (`tools/tuning-run.py`): the native three-process cluster
  (`deploy/native-cluster.sh`, real fsync, no VM), a 10 s warm-up run, then 25 s of open-loop load at 1,500
  requests a second, half reads and half writes, with every node's `/metrics` read before and after. Per
  request served: bytes allocated (a new `tars_jvm_allocated_bytes_total`), processor time, bytes and
  frames sent by the leader (a new `tars_net_sent_bytes_total`); and the generator's latency percentiles.
  Three runs per setting. Flame graphs come from a separate pass afterwards, because attaching the
  profiler pauses the node.
- **The engine experiment** uses `tars-bench engine --bloom-bits N`; its missing-key phase prints the
  measured false-positive rate: files checked whose filter still said "maybe", over files checked.
- **Write-ups** live in `docs/tuning/`, one per experiment, with the flame graphs beside them, labelled
  as macOS runs until 9b repeats the measurements on Linux (ADR 0056).

## Consequences

- Planted bug B7 (lease reads under clock skew) depends on message timing; the change in message pattern
  moves which seeds find it. Its detection rate is measured again, and the test's seed budget follows.
- The defaults that ship are whatever the measurements support; each write-up says which and why.
