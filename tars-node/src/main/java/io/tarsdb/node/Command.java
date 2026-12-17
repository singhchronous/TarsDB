package io.tarsdb.node;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.protocol.ClientRequest;
import java.util.Optional;

/**
 * A command in a Raft log entry: what the state machine applies (design 9.2, ADR 0037).
 *
 * <pre>
 *   (empty)          a leader's no-op
 *   1                RegisterClient
 *   2 client seq key value                   Put
 *   3 client seq key                         Delete
 *   4 client seq key expected value          CompareAndSet
 * </pre>
 *
 * <p>Integers are varints, byte strings length-prefixed, and {@code expected} is a presence byte followed by
 * the value if present (the same conventions as the messages, ADR 0013).
 */
public sealed interface Command {

    /** A leader's first entry in its term (design 8.4); it changes nothing. */
    record Noop() implements Command {}

    /** design 9.2, step 1: the new client's id is the index of this entry. */
    record Register() implements Command {}

    /** A write, numbered within its client's session. */
    sealed interface Write extends Command {
        long clientId();

        long sequence();

        Bytes key();
    }

    record Put(long clientId, long sequence, Bytes key, Bytes value) implements Write {}

    record Delete(long clientId, long sequence, Bytes key) implements Write {}

    record CompareAndSet(long clientId, long sequence, Bytes key, Optional<Bytes> expected, Bytes value)
            implements Write {}

    /** The command a client's write request asks for. */
    static Command of(ClientRequest request) {
        return switch (request) {
            case ClientRequest.Register _ -> new Register();
            case ClientRequest.Put p -> new Put(p.clientId(), p.sequence(), p.key(), p.value());
            case ClientRequest.Delete d -> new Delete(d.clientId(), d.sequence(), d.key());
            case ClientRequest.CompareAndSet c ->
                new CompareAndSet(c.clientId(), c.sequence(), c.key(), c.expected(), c.value());
            case ClientRequest.Get _ -> throw new IllegalArgumentException("reads do not go through the log");
        };
    }

    int REGISTER = 1;
    int PUT = 2;
    int DELETE = 3;
    int COMPARE_AND_SET = 4;

    /** The bytes of a log entry's command. */
    static Bytes encode(Command command) {
        ByteWriter out = new ByteWriter(32);
        switch (command) {
            case Noop _ -> {
                return Bytes.EMPTY;
            }
            case Register _ -> out.writeByte(REGISTER);
            case Put p -> {
                out.writeByte(PUT).writeVarLong(p.clientId()).writeVarLong(p.sequence());
                out.writeLengthPrefixed(p.key()).writeLengthPrefixed(p.value());
            }
            case Delete d -> {
                out.writeByte(DELETE).writeVarLong(d.clientId()).writeVarLong(d.sequence());
                out.writeLengthPrefixed(d.key());
            }
            case CompareAndSet c -> {
                out.writeByte(COMPARE_AND_SET).writeVarLong(c.clientId()).writeVarLong(c.sequence());
                out.writeLengthPrefixed(c.key());
                if (c.expected().isPresent()) {
                    out.writeByte(1).writeLengthPrefixed(c.expected().get());
                } else {
                    out.writeByte(0);
                }
                out.writeLengthPrefixed(c.value());
            }
        }
        return out.toBytes();
    }

    /**
     * Reads a log entry's command.
     *
     * @throws CorruptionException if the bytes are not a command: they passed the log's checksum, so they
     *     are what was written, and the node must not guess (design 7.7)
     */
    static Command decode(Bytes bytes) {
        if (bytes.isEmpty()) {
            return new Noop();
        }
        ByteReader in = new ByteReader(bytes.toByteArray());
        try {
            Command command = switch (in.readByte()) {
                case REGISTER -> new Register();
                case PUT ->
                    new Put(in.readVarLong(), in.readVarLong(), in.readLengthPrefixed(), in.readLengthPrefixed());
                case DELETE -> new Delete(in.readVarLong(), in.readVarLong(), in.readLengthPrefixed());
                case COMPARE_AND_SET -> {
                    long client = in.readVarLong();
                    long sequence = in.readVarLong();
                    Bytes key = in.readLengthPrefixed();
                    Optional<Bytes> expected = switch (in.readByte()) {
                        case 0 -> Optional.empty();
                        case 1 -> Optional.of(in.readLengthPrefixed());
                        default -> throw new DecodeException("bad presence byte");
                    };
                    yield new CompareAndSet(client, sequence, key, expected, in.readLengthPrefixed());
                }
                default -> throw new DecodeException("unknown command type");
            };
            if (!in.isAtEnd()) {
                throw new DecodeException(in.remaining() + " bytes after the command");
            }
            return command;
        } catch (DecodeException | IllegalArgumentException e) {
            throw new CorruptionException("unreadable command in the Raft log: " + e.getMessage(), e);
        }
    }
}
