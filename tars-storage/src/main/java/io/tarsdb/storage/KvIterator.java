package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.io.IOException;

/**
 * An ordered scan of the live keys in the engine (design 6.1).
 *
 * <p>A scan sees the engine as it was when the scan was created: writes made afterwards are invisible to it,
 * however long it is kept (ADR 0029). Deleted keys never appear; each key appears once, with its newest value
 * as of that moment.
 *
 * <p>Not positioned when created: call {@link #seekToFirst} or {@link #seek} first.
 *
 * <p><b>Close it.</b> To keep its promise, an open scan keeps alive every file and every old version of a key
 * it may still need: compaction leaves them in place until the scan is closed (ADR 0033). A scan never
 * closed keeps that data on disk until the engine closes.
 *
 * <pre>{@code
 * try (KvIterator it = engine.iterator()) {
 *     for (it.seekToFirst(); it.isValid(); it.next()) {
 *         use(it.key(), it.value());
 *     }
 * }
 * }</pre>
 */
public interface KvIterator extends AutoCloseable {

    /** Moves to the smallest live key. */
    void seekToFirst() throws IOException;

    /** Moves to the smallest live key at or after {@code key}. */
    void seek(Bytes key) throws IOException;

    /** True if positioned on a key. */
    boolean isValid();

    /** The current key. Only while {@link #isValid}. */
    Bytes key();

    /** The current key's value. Only while {@link #isValid}. */
    Bytes value();

    /** Moves to the next live key. Only while {@link #isValid}. */
    void next() throws IOException;

    /** Releases what the scan keeps alive. Afterwards every other method throws. Closing twice is harmless. */
    @Override
    void close();
}
