/**
 * Wires a node together: event loop, Raft, state machine, client sessions, message codec.
 *
 * <p>Design sections 5.5, 9 and 11.1. Milestone 4 brings the Raft side ({@link io.tarsdb.node.RaftNode},
 * {@link io.tarsdb.node.MessageCodec}); the state machine and sessions follow in milestone 5. Core module:
 * obeys the determinism rules of design section 5.4.
 */
package io.tarsdb.node;
