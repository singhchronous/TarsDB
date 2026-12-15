package io.tarsdb.common;

/**
 * Bytes could not be decoded: they end too early, or hold a value that is out of range.
 *
 * <p>This exception says only that some bytes are malformed. What that means depends on where they came
 * from, so the caller decides:
 *
 * <ul>
 *   <li>a network frame: close the connection (design 11.1);
 *   <li>data on disk that already passed its checksum: a bug or corruption, which stops the node by
 *       throwing {@link CorruptionException}.
 * </ul>
 */
public final class DecodeException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public DecodeException(String message) {
        super(message);
    }
}
