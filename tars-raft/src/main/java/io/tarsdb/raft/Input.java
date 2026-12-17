package io.tarsdb.raft;

/** One thing that happens to a Raft node; {@link RaftCore#step} takes one at a time (design 5.6). */
public sealed interface Input {

    /** One tick of the node's local clock has passed (design 8.2). */
    record Tick() implements Input {}

    /** A message arrived from peer {@code from}. */
    record Receive(int from, Message message) implements Input {}
}
