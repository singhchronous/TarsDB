package io.tarsdb.raft;

/** A message for the node to send to peer {@code to}. */
public record Outbound(int to, Message message) {}
