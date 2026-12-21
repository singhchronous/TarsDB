package io.tarsdb.envreal;

import io.tarsdb.common.DecodeException;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * One outbound connection that keeps itself up (design 11.2): it connects, sends the handshake, then writes
 * frames from its {@link Outbox}; when the connection fails it waits, with backoff, and connects again.
 *
 * <p>Nodes use it towards each peer, write-only: a peer's answers come back on the peer's own connection.
 * Clients use it towards each node, and read the node's replies from the same connection.
 *
 * <p>Runs on its own virtual thread (ADR 0052), so blocking reads and writes block nothing else.
 */
final class Dialer {

    /** Backoff between attempts: from 50 ms, doubling, up to 1 s, each with up to 50% random extra. */
    private static final long FIRST_BACKOFF_MILLIS = 50;

    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong sentBytes = new AtomicLong();
    private final AtomicLong connects = new AtomicLong();

    private static final long MAX_BACKOFF_MILLIS = 1_000;
    private static final int CONNECT_TIMEOUT_MILLIS = 1_000;
    static final int BUFFER_BYTES = 64 << 10;

    private final String name;
    private final InetSocketAddress address;
    private final byte[] handshake;
    private final Outbox outbox;
    private final Consumer<byte[]> onMessage; // null: write-only
    private final Consumer<String> events;
    private final Thread thread;
    private volatile boolean closed;
    private volatile Socket socket;

    /**
     * @param onMessage receives each message the other end sends back, on the reader's thread; null if the
     *     connection is write-only
     * @param events notes for the log: connected, lost
     */
    Dialer(
            String name,
            InetSocketAddress address,
            Frames.Handshake handshake,
            int outboxFrames,
            Consumer<byte[]> onMessage,
            Consumer<String> events) {
        this.name = name;
        this.address = address;
        this.handshake = Frames.handshake(handshake);
        this.outbox = new Outbox(outboxFrames);
        this.onMessage = onMessage;
        this.events = events;
        this.thread = Thread.ofVirtual().name(name).unstarted(this::run);
    }

    void start() {
        thread.start();
    }

    /** Queues a message; never blocks (design 11.2). */
    void send(byte[] message) {
        outbox.add(Frames.message(message));
    }

    long dropped() {
        return outbox.dropped();
    }

    /** Frames written to a connection (design 16.2). */
    long sent() {
        return sent.get();
    }

    /** Bytes of frames written to a connection. */
    long sentBytes() {
        return sentBytes.get();
    }

    /** Connections made, the first included: more than one means reconnects. */
    long connects() {
        return connects.get();
    }

    /** Frames waiting in the outbox now. */
    int queued() {
        return outbox.size();
    }

    private void run() {
        long backoff = FIRST_BACKOFF_MILLIS;
        while (!closed) {
            Socket s = new Socket();
            socket = s;
            boolean connected = false;
            try {
                // Looked up on every attempt: a restarted container may come back at another address.
                s.connect(new InetSocketAddress(address.getHostString(), address.getPort()), CONNECT_TIMEOUT_MILLIS);
                s.setTcpNoDelay(true);
                connected = true;
                if (closed) {
                    return;
                }
                OutputStream out = new BufferedOutputStream(s.getOutputStream(), BUFFER_BYTES);
                out.write(handshake);
                out.flush();
                events.accept(name + ": connected to " + where());
                connects.incrementAndGet();
                backoff = FIRST_BACKOFF_MILLIS;
                if (onMessage != null) {
                    InputStream in = new BufferedInputStream(s.getInputStream(), BUFFER_BYTES);
                    Thread.ofVirtual().name(name + "-reader").start(() -> read(s, in));
                }
                while (true) {
                    byte[] frame = outbox.take();
                    out.write(frame);
                    sent.incrementAndGet();
                    sentBytes.addAndGet(frame.length);
                    if (outbox.isEmpty()) {
                        out.flush(); // one flush per burst, not per frame
                    }
                }
            } catch (IOException e) {
                if (connected && !closed) {
                    events.accept(name + ": connection to " + where() + " lost: " + e.getMessage());
                }
            } catch (InterruptedException e) {
                return; // closed
            } finally {
                closeQuietly(s);
            }
            try {
                long jitter = ThreadLocalRandom.current().nextLong(backoff / 2 + 1);
                Thread.sleep(backoff + jitter);
            } catch (InterruptedException e) {
                return;
            }
            backoff = Math.min(backoff * 2, MAX_BACKOFF_MILLIS);
        }
    }

    private String where() {
        return address.getHostString() + ":" + address.getPort();
    }

    /** Reads replies until the connection ends; then closes it, so the writer notices and reconnects. */
    private void read(Socket s, InputStream in) {
        try {
            while (true) {
                onMessage.accept(Frames.readMessage(in));
            }
        } catch (IOException | DecodeException | IllegalStateException e) {
            // ended, damaged, or the event loop stopped: in every case this connection is finished
        } finally {
            closeQuietly(s);
        }
    }

    /** Stops for good. */
    void close() {
        closed = true;
        thread.interrupt();
        Socket s = socket;
        if (s != null) {
            closeQuietly(s);
        }
    }

    static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException e) {
            // nothing more to do with it
        }
    }
}
