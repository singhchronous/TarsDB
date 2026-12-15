package io.tarsdb.env;

/**
 * Sends and receives messages as encoded bytes (design 5.2, 11.1, 11.2).
 *
 * <p>Messages cross this boundary as bytes, not Java objects. The simulator therefore runs every message
 * through the real encoder and decoder, so the codec is tested on every simulated message (design 11.1).
 *
 * <p>Core code assumes nothing about delivery: a message may be lost, delayed, duplicated or reordered.
 * Raft tolerates all four. The simulated network does all four on purpose, which makes it harsher than TCP;
 * real behaviour is a subset of what is tested (design 11.2).
 *
 * <p>Sending never blocks. If a peer's outbound queue is full, a message is dropped, which Raft also
 * tolerates.
 */
public interface Network {

    /** Queues {@code message} for delivery to {@code to}. Never blocks; may silently drop. */
    void send(Endpoint to, byte[] message);

    /**
     * Sets the handler for incoming messages. Each message is delivered on the event loop.
     *
     * <p>Called once, while the node starts.
     */
    void setReceiver(Receiver receiver);

    /** Handles one incoming message. */
    @FunctionalInterface
    interface Receiver {
        void onMessage(Endpoint from, byte[] message);
    }

    /**
     * Who a message is from or to: another node of the cluster, or a connected client.
     *
     * <p>A sealed interface, so code that switches on it must handle both kinds.
     */
    sealed interface Endpoint {

        /** A cluster node. Ids run from 1 to the cluster size (design 11.6, {@code node.id}). */
        record Node(int id) implements Endpoint {
            public Node {
                if (id < 1) {
                    throw new IllegalArgumentException("node ids start at 1: " + id);
                }
            }
        }

        /**
         * A client connection, numbered by the receiving node. Replies go back over the same connection.
         *
         * <p>This is a transport-level id, not the client's session id (design 9.2), which comes from the
         * Raft log.
         */
        record Client(long connectionId) implements Endpoint {}
    }
}
