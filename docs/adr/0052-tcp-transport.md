# 0052. The TCP transport: frames, handshake, connections and queues

- **Status:** accepted
- **Date:** 2026-12-21
- **Design section:** 11.1, 11.2, 5.4

## Context

Design 11.1 gives the frame (length, CRC32C, type, body; at most 4 MiB) and says the first frame on any
connection is a handshake. Design 11.2 says each node keeps one outbound connection per peer, reconnects
with backoff, and never blocks the event loop: a bounded queue per peer drops the oldest message when full.
It leaves open what the frame's type byte distinguishes, who sends the handshake, which connection replies
travel on, how clients are told apart from nodes, the backoff and queue sizes, and how the network threads
reach the single-threaded core.

## Decision

- **Frame types.** The type byte says what the frame carries: `1` handshake, `2` message. A message's body
  is the `MessageCodec` encoding, which carries its own type: the codec the simulator already exercises on
  every message (design 11.1) is used unchanged, and the frame layer knows nothing of Raft.
- **The length** counts the rest of the frame: checksum, type and body. A length above 4 MiB, a bad checksum
  or an unknown type is a `DecodeException`; a connection that ends inside a frame is an `IOException`. Both
  close the connection.
- **Handshake.** Only the side that opens a connection sends one: protocol version (1), cluster id, and its
  node id, with node id 0 for a client. The listener checks it within 5 s: a wrong version or cluster, a node
  id that is not a peer, or a node on the client port closes the connection. A handshake anywhere but first
  is an unknown frame there.
- **Connections between nodes are one-way.** Node A sends to B only on the connection A opened to B, and B
  answers on the one B opened to A. Each pair has two connections, each with one writer and one reader, and
  "one outbound connection per peer" holds literally. A connection that drops loses what was in flight;
  Raft retries (design 11.2).
- **Client connections are two-way.** A client opens one connection per node it talks to and gets its
  replies on it; the node gives each client connection an id and its own queue and writer thread.
- **Threads** (decided with the design's owner at the start of milestone 8): one virtual thread per
  connection reader and writer, with blocking IO. Readers hand each decoded message to the node's event loop
  (`EventLoop.post`), so the core still runs on one thread and the determinism rules (design 5.4) hold for
  every core module. A dedicated timer thread posts timer callbacks to the loop, and a cancelled timer is
  checked on the loop, so a callback cancelled after it was queued does not run.
- **Queues and backoff.** Each peer's queue holds 1,024 messages and drops the oldest when full, counting
  the drops. Reconnects back off from 50 ms, doubling to 1 s, plus up to half again at random, so nodes
  restarting together do not retry in step. A host name is looked up again on every attempt, so a container
  that comes back with a new address is found.
- **Buffered writes.** A writer flushes when its queue is empty, so a burst of messages goes out in few
  packets; `TCP_NODELAY` is set so a lone message is not held back.

## Alternatives rejected

- **Netty or NIO selectors.** More code to read and a dependency, for a three-node cluster that virtual
  threads serve with plain blocking calls.
- **Replies on the same connection between nodes.** Would need a handshake from each side or a rule for
  which of two simultaneous connections wins.
- **Blocking the sender when a queue is full.** Design 11.2 forbids it: a slow peer would stall the leader.

## Consequences

The transport is tested on real sockets: frames round-trip and every flipped bit is caught (property tests);
nodes exchange messages, a client of another cluster is refused, and a restarted peer is reached again.
