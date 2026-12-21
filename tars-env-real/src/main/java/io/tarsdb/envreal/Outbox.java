package io.tarsdb.envreal;

import java.util.ArrayDeque;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The frames waiting to go out on one connection (design 11.2): bounded, and when full the oldest frame is
 * dropped to make room. The event loop adds frames and never waits; one writer thread takes them.
 *
 * <p>Dropping is safe because Raft retries everything it sends, and a client retries its request: a dropped
 * frame costs time, never correctness. Dropping the oldest rather than the newest keeps what is sent current.
 */
final class Outbox {

    private final int capacity;
    private final ArrayDeque<byte[]> frames = new ArrayDeque<>();
    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private long dropped;

    Outbox(int capacity) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity " + capacity);
        }
        this.capacity = capacity;
    }

    /** Adds a frame; never blocks. */
    void add(byte[] frame) {
        lock.lock();
        try {
            if (frames.size() == capacity) {
                frames.pollFirst();
                dropped++;
            }
            frames.addLast(frame);
            notEmpty.signal();
        } finally {
            lock.unlock();
        }
    }

    /** Waits for a frame and removes it. */
    byte[] take() throws InterruptedException {
        lock.lock();
        try {
            while (frames.isEmpty()) {
                notEmpty.await();
            }
            return frames.pollFirst();
        } finally {
            lock.unlock();
        }
    }

    /** True if no frame is waiting, so the writer should flush what it has written. */
    boolean isEmpty() {
        lock.lock();
        try {
            return frames.isEmpty();
        } finally {
            lock.unlock();
        }
    }

    /** Frames waiting now. */
    int size() {
        lock.lock();
        try {
            return frames.size();
        } finally {
            lock.unlock();
        }
    }

    /** Frames dropped because the outbox was full. */
    long dropped() {
        lock.lock();
        try {
            return dropped;
        } finally {
            lock.unlock();
        }
    }
}
