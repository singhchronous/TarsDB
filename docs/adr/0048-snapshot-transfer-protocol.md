# 0048. The snapshot transfer protocol

- **Status:** accepted
- **Date:** 2026-12-18
- **Design section:** 10.4, 10.6, 11.1

## Context

Design 10.4 says the leader sends a checkpoint's files in chunks with InstallSnapshot, one chunk in flight, and
that the follower replies with the bytes it has stored so a broken transfer resumes. It does not say what a
reply carries besides that count, in what order the files go, how the follower knows a chunk belongs to the
transfer it is receiving, or what survives a follower restart.

## Decision

- **One stream.** The checkpoint is sent as one byte stream: first the description file `CHECKPOINT` (ADR
  0051), then the files it lists, in its order: SSTables by number, then the manifest, then `CURRENT`. Each
  `InstallSnapshot` carries the file's name and the offset in that file; `done` marks the last chunk of the
  stream. Since the description arrives first, the follower knows every file's name and size before any data.
- **Replies.** `InstallSnapshotReply(term, lastIncludedIndex, bytesStored, done)`. `bytesStored` counts the
  whole stream, not one file, so a single number says where to resume. `lastIncludedIndex` lets the leader
  drop replies to an older transfer. `done` says the snapshot is installed, or was not needed (design 10.6:
  its index is at or below the follower's commit index); only then does the leader send AppendEntries from
  the snapshot index on.
- **Which transfer.** A transfer is named by (term, leader, index, last term). A chunk with another name throws
  away what was stored and starts again. Within one name the leader never changes the checkpoint: a new
  checkpoint is taken only when the old one is older than the leader's log, so its index is higher.
- **Order is checked.** A chunk is stored only if it starts exactly where the stored stream ends: the next
  bytes of the current file, or offset 0 of the file the description lists next. Anything else (a duplicate,
  a late chunk) is ignored, and the reply repeats the stored count.
- **Pacing.** One chunk in flight. A chunk with no reply for a heartbeat interval is sent again from the last
  stored count. While a transfer runs the leader sends that follower no AppendEntries and no heartbeats
  (design 10.6); the chunks keep its election timer quiet.
- **Restarts.** What a follower received lives only as long as its process: startup deletes `incoming`, and
  the next chunk's reply says 0, so the leader starts over. A leader that loses leadership or moves to a new
  term drops its transfers.
- **Chunk size.** 1 MiB by default (`RaftNode.Options.snapshotChunkBytes`); the simulator picks 512 bytes to
  4 KiB per seed so transfers take many chunks.

## Alternatives rejected

- **Resuming across a follower restart.** It would need the follower to trust a half-written directory
  after a crash, file by file, with the risk of keeping torn data. Snapshots are rare and the engine small
  relative to the network, so starting over is cheaper than the code and the risk.
- **Per-file acknowledgements.** More state on both sides for nothing a stream offset cannot say.

## Consequences

The message types 5 and 6 of the node protocol. The simulator counts resent chunks and restarted transfers,
and a test fails if either never happens (design 14.5).
