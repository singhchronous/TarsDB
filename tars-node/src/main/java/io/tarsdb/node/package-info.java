/**
 * Wires a node together: event loop, Raft, state machine, client sessions, message codec.
 *
 * <p>Design sections 5.5, 5.8, 5.9, 9 and 11.1: {@link io.tarsdb.node.RaftNode} runs the event loop,
 * {@link io.tarsdb.node.StateMachine} applies committed {@link io.tarsdb.node.Command}s to the storage engine
 * with client sessions, and {@link io.tarsdb.node.MessageCodec} turns Raft messages into bytes. Core module:
 * obeys the determinism rules of design section 5.4.
 */
package io.tarsdb.node;
