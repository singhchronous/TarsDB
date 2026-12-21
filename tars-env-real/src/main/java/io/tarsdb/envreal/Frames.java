package io.tarsdb.envreal;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Crc32c;
import io.tarsdb.common.DecodeException;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Frames on a TCP connection (design 11.1, ADR 0052).
 *
 * <pre>
 *   length    4 bytes, little-endian: bytes after this field (checksum, type and body)
 *   checksum  4 bytes, little-endian: CRC32C of type and body
 *   type      1 byte: {@link #HANDSHAKE} or {@link #MESSAGE}
 *   body      the rest
 * </pre>
 *
 * <p>The first frame on every connection is a {@link Handshake}; after it, every frame is a {@link #MESSAGE}
 * whose body is one encoded message, a Raft message or a client request or reply, depending on who sent the
 * handshake. A bad checksum, an unknown type or a length above {@link #MAX_FRAME_BYTES} closes the
 * connection: nothing after a damaged frame on a stream can be trusted.
 */
public final class Frames {

    /** design 11.1: the longest frame accepted. Snapshot chunks and AppendEntries batches stay under 1 MiB. */
    public static final int MAX_FRAME_BYTES = 4 << 20;

    /** The wire protocol's version, sent in every handshake. */
    public static final int PROTOCOL_VERSION = 1;

    /** The first frame on a connection. */
    public static final byte HANDSHAKE = 1;

    /** Every later frame. */
    public static final byte MESSAGE = 2;

    /** Checksum and type, after the length. */
    private static final int HEADER_AFTER_LENGTH = 5;

    private Frames() {}

    /**
     * Who is on the other end (design 11.1): the protocol version, the cluster, and the sender's node id, or
     * {@link #CLIENT} for a client.
     */
    public record Handshake(int version, long clusterId, int nodeId) {

        /** The node id a client sends. Node ids start at 1. */
        public static final int CLIENT = 0;

        public Handshake {
            if (nodeId < 0) {
                throw new IllegalArgumentException("negative node id " + nodeId);
            }
        }

        byte[] encode() {
            return new ByteWriter(16)
                    .writeVarInt(version)
                    .writeFixed64(clusterId)
                    .writeVarInt(nodeId)
                    .toByteArray();
        }

        static Handshake decode(byte[] body) {
            ByteReader in = new ByteReader(body);
            Handshake handshake;
            try {
                handshake = new Handshake(in.readVarInt(), in.readFixed64(), in.readVarInt());
            } catch (IllegalArgumentException e) {
                throw new DecodeException("bad handshake: " + e.getMessage());
            }
            if (in.remaining() != 0) {
                throw new DecodeException("bad handshake: " + in.remaining() + " bytes too many");
            }
            return handshake;
        }
    }

    /** One frame read from a connection. */
    public record Frame(byte type, byte[] body) {}

    /** A frame carrying {@code body}. */
    public static byte[] message(byte[] body) {
        return encode(MESSAGE, body);
    }

    /** The handshake frame. */
    public static byte[] handshake(Handshake handshake) {
        return encode(HANDSHAKE, handshake.encode());
    }

    static byte[] encode(byte type, byte[] body) {
        int length = HEADER_AFTER_LENGTH + body.length;
        if (length > MAX_FRAME_BYTES) {
            throw new IllegalArgumentException("a frame of " + length + " bytes is over the limit");
        }
        // One array, written in place: the body is copied once, and the checksum is computed over the frame's
        // own bytes rather than over a separate copy of type and body (ADR 0057).
        byte[] frame = new byte[4 + length];
        putFixed32(frame, 0, length);
        frame[8] = type;
        System.arraycopy(body, 0, frame, 9, body.length);
        putFixed32(frame, 4, Crc32c.of(frame, 8, 1 + body.length));
        return frame;
    }

    private static void putFixed32(byte[] into, int at, int value) {
        into[at] = (byte) value;
        into[at + 1] = (byte) (value >>> 8);
        into[at + 2] = (byte) (value >>> 16);
        into[at + 3] = (byte) (value >>> 24);
    }

    /**
     * Reads one whole frame.
     *
     * @throws EOFException if the connection ended cleanly before a frame started
     * @throws DecodeException if the frame is damaged, too long or of an unknown type: close the connection
     * @throws IOException if the connection failed, or ended in the middle of a frame
     */
    public static Frame read(InputStream in) throws IOException {
        byte[] lengthBytes = new byte[4];
        int first = in.read();
        if (first < 0) {
            throw new EOFException("connection closed");
        }
        lengthBytes[0] = (byte) first;
        readFully(in, lengthBytes, 1, 3);
        long length = new ByteReader(lengthBytes).readFixed32() & 0xFFFF_FFFFL;
        if (length < HEADER_AFTER_LENGTH || length > MAX_FRAME_BYTES) {
            throw new DecodeException("frame length " + length + " is outside 5 to " + MAX_FRAME_BYTES);
        }
        byte[] rest = new byte[(int) length];
        readFully(in, rest, 0, rest.length);
        int checksum = new ByteReader(rest).readFixed32();
        if (Crc32c.of(rest, 4, rest.length - 4) != checksum) {
            throw new DecodeException("frame checksum mismatch");
        }
        byte type = rest[4];
        if (type != HANDSHAKE && type != MESSAGE) {
            throw new DecodeException("unknown frame type " + type);
        }
        return new Frame(type, Arrays.copyOfRange(rest, HEADER_AFTER_LENGTH, rest.length));
    }

    /** Reads the handshake that must open a connection. */
    public static Handshake readHandshake(InputStream in) throws IOException {
        Frame frame = read(in);
        if (frame.type() != HANDSHAKE) {
            throw new DecodeException("the first frame is not a handshake");
        }
        return Handshake.decode(frame.body());
    }

    /** Reads a frame after the handshake, which must be a message; returns its body. */
    public static byte[] readMessage(InputStream in) throws IOException {
        Frame frame = read(in);
        if (frame.type() != MESSAGE) {
            throw new DecodeException("a second handshake");
        }
        return frame.body();
    }

    private static void readFully(InputStream in, byte[] buffer, int offset, int count) throws IOException {
        int done = 0;
        while (done < count) {
            int n = in.read(buffer, offset + done, count - done);
            if (n < 0) {
                throw new EOFException("connection closed in the middle of a frame");
            }
            done += n;
        }
    }
}
