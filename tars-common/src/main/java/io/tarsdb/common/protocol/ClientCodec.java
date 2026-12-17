package io.tarsdb.common.protocol;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.protocol.ClientRequest.CompareAndSet;
import io.tarsdb.common.protocol.ClientRequest.Delete;
import io.tarsdb.common.protocol.ClientRequest.Get;
import io.tarsdb.common.protocol.ClientRequest.Put;
import io.tarsdb.common.protocol.ClientRequest.Register;
import io.tarsdb.common.protocol.ClientRequest.Reply;
import java.util.Optional;

/**
 * Client requests and replies to bytes and back (design 11.1, ADR 0013), in the same style as the Raft
 * messages: a type byte, then the fields in order, integers as varints, byte strings length-prefixed, an
 * optional value as a presence byte and then the value.
 */
public final class ClientCodec {

    private static final int REGISTER = 1;
    private static final int PUT = 2;
    private static final int DELETE = 3;
    private static final int COMPARE_AND_SET = 4;
    private static final int GET = 5;

    private static final int OK = 1;
    private static final int NOT_FOUND = 2;
    private static final int CAS_FAILED = 3;
    private static final int REGISTERED = 4;
    private static final int NOT_LEADER = 5;
    private static final int BUSY = 6;
    private static final int SESSION_EXPIRED = 7;
    private static final int KEY_TOO_LARGE = 8;
    private static final int VALUE_TOO_LARGE = 9;

    private ClientCodec() {}

    public static byte[] encode(ClientRequest request) {
        ByteWriter out = new ByteWriter(32);
        switch (request) {
            case Register r -> out.writeByte(REGISTER).writeVarLong(r.requestId());
            case Put p -> {
                out.writeByte(PUT).writeVarLong(p.requestId()).writeVarLong(p.clientId());
                out.writeVarLong(p.sequence()).writeLengthPrefixed(p.key()).writeLengthPrefixed(p.value());
            }
            case Delete d -> {
                out.writeByte(DELETE).writeVarLong(d.requestId()).writeVarLong(d.clientId());
                out.writeVarLong(d.sequence()).writeLengthPrefixed(d.key());
            }
            case CompareAndSet c -> {
                out.writeByte(COMPARE_AND_SET).writeVarLong(c.requestId()).writeVarLong(c.clientId());
                out.writeVarLong(c.sequence()).writeLengthPrefixed(c.key());
                writeOptional(out, c.expected());
                out.writeLengthPrefixed(c.value());
            }
            case Get g ->
                out.writeByte(GET)
                        .writeVarLong(g.requestId())
                        .writeLengthPrefixed(g.key())
                        .writeByte(g.mode().code());
        }
        return out.toByteArray();
    }

    /**
     * @throws DecodeException if the bytes are not one whole request
     */
    public static ClientRequest decodeRequest(byte[] bytes) {
        ByteReader in = new ByteReader(bytes);
        ClientRequest request;
        try {
            request = switch (in.readByte()) {
                case REGISTER -> new Register(in.readVarLong());
                case PUT ->
                    new Put(
                            in.readVarLong(),
                            in.readVarLong(),
                            in.readVarLong(),
                            in.readLengthPrefixed(),
                            in.readLengthPrefixed());
                case DELETE ->
                    new Delete(in.readVarLong(), in.readVarLong(), in.readVarLong(), in.readLengthPrefixed());
                case COMPARE_AND_SET ->
                    new CompareAndSet(
                            in.readVarLong(),
                            in.readVarLong(),
                            in.readVarLong(),
                            in.readLengthPrefixed(),
                            readOptional(in),
                            in.readLengthPrefixed());
                case GET -> new Get(in.readVarLong(), in.readLengthPrefixed(), ReadMode.ofCode(in.readByte()));
                default -> throw new DecodeException("unknown request type");
            };
        } catch (IllegalArgumentException e) {
            throw new DecodeException("bad request: " + e.getMessage());
        }
        expectEnd(in);
        return request;
    }

    public static byte[] encode(Reply reply) {
        ByteWriter out = new ByteWriter(16);
        out.writeVarLong(reply.requestId());
        writeResult(out, reply.result());
        return out.toByteArray();
    }

    /**
     * @throws DecodeException if the bytes are not one whole reply
     */
    public static Reply decodeReply(byte[] bytes) {
        ByteReader in = new ByteReader(bytes);
        Reply reply;
        try {
            reply = new Reply(in.readVarLong(), readResult(in));
        } catch (IllegalArgumentException e) {
            throw new DecodeException("bad reply: " + e.getMessage());
        }
        expectEnd(in);
        return reply;
    }

    /** A result alone, as the state machine stores it in a session (design 9.2). */
    public static Bytes encode(Result result) {
        ByteWriter out = new ByteWriter(8);
        writeResult(out, result);
        return out.toBytes();
    }

    /**
     * @throws DecodeException if the bytes are not one whole result
     */
    public static Result decodeResult(Bytes bytes) {
        ByteReader in = new ByteReader(bytes.toByteArray());
        Result result;
        try {
            result = readResult(in);
        } catch (IllegalArgumentException e) {
            throw new DecodeException("bad result: " + e.getMessage());
        }
        expectEnd(in);
        return result;
    }

    private static void writeResult(ByteWriter out, Result result) {
        switch (result) {
            case Result.Ok ok -> {
                out.writeByte(OK);
                writeOptional(out, ok.value());
            }
            case Result.NotFound _ -> out.writeByte(NOT_FOUND);
            case Result.CasFailed failed -> {
                out.writeByte(CAS_FAILED);
                writeOptional(out, failed.current());
            }
            case Result.Registered registered -> out.writeByte(REGISTERED).writeVarLong(registered.clientId());
            case Result.NotLeader notLeader ->
                out.writeByte(NOT_LEADER).writeVarInt(notLeader.hint().orElse(0));
            case Result.Busy _ -> out.writeByte(BUSY);
            case Result.SessionExpired _ -> out.writeByte(SESSION_EXPIRED);
            case Result.KeyTooLarge _ -> out.writeByte(KEY_TOO_LARGE);
            case Result.ValueTooLarge _ -> out.writeByte(VALUE_TOO_LARGE);
        }
    }

    private static Result readResult(ByteReader in) {
        return switch (in.readByte()) {
            case OK -> new Result.Ok(readOptional(in));
            case NOT_FOUND -> new Result.NotFound();
            case CAS_FAILED -> new Result.CasFailed(readOptional(in));
            case REGISTERED -> new Result.Registered(in.readVarLong());
            case NOT_LEADER -> {
                int hint = in.readVarInt();
                if (hint < 0) {
                    throw new DecodeException("bad leader hint " + hint);
                }
                yield new Result.NotLeader(hint == 0 ? Optional.empty() : Optional.of(hint));
            }
            case BUSY -> new Result.Busy();
            case SESSION_EXPIRED -> new Result.SessionExpired();
            case KEY_TOO_LARGE -> new Result.KeyTooLarge();
            case VALUE_TOO_LARGE -> new Result.ValueTooLarge();
            default -> throw new DecodeException("unknown result type");
        };
    }

    private static void writeOptional(ByteWriter out, Optional<Bytes> value) {
        if (value.isPresent()) {
            out.writeByte(1).writeLengthPrefixed(value.get());
        } else {
            out.writeByte(0);
        }
    }

    private static Optional<Bytes> readOptional(ByteReader in) {
        return switch (in.readByte()) {
            case 0 -> Optional.empty();
            case 1 -> Optional.of(in.readLengthPrefixed());
            default -> throw new DecodeException("bad presence byte");
        };
    }

    private static void expectEnd(ByteReader in) {
        if (!in.isAtEnd()) {
            throw new DecodeException(in.remaining() + " bytes after the message");
        }
    }
}
