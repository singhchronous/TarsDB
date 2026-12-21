package io.tarsdb.node;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.VarInts;
import io.tarsdb.raft.Entry;
import io.tarsdb.raft.Message;
import io.tarsdb.raft.Message.AppendEntries;
import io.tarsdb.raft.Message.AppendEntriesReply;
import io.tarsdb.raft.Message.InstallSnapshot;
import io.tarsdb.raft.Message.InstallSnapshotReply;
import io.tarsdb.raft.Message.RequestVote;
import io.tarsdb.raft.Message.RequestVoteReply;
import java.util.ArrayList;
import java.util.List;

/**
 * Raft messages to bytes and back (design 11.1, ADR 0013): a type byte, then the fields in order, integers
 * as varints, byte strings length-prefixed, booleans as one byte.
 *
 * <p>This is a frame's body. The length and checksum around it belong to the transport: the real one adds
 * them in milestone 8; the simulated network delivers whole messages and does not damage them. Every
 * message is encoded and decoded even in the simulator (design 12.3), so the codec is tested by every run.
 */
public final class MessageCodec {

    private static final int REQUEST_VOTE = 1;
    private static final int REQUEST_VOTE_REPLY = 2;
    private static final int APPEND_ENTRIES = 3;
    private static final int APPEND_ENTRIES_REPLY = 4;
    private static final int INSTALL_SNAPSHOT = 5;
    private static final int INSTALL_SNAPSHOT_REPLY = 6;

    private MessageCodec() {}

    /** The exact length of {@link #encode}'s result: the same fields, counted instead of written. */
    static int encodedSize(Message message) {
        return switch (message) {
            case RequestVote m -> 1 + v(m.term()) + v(m.candidateId()) + v(m.lastLogIndex()) + v(m.lastLogTerm()) + 1;
            case RequestVoteReply m -> 1 + v(m.term()) + 1 + 1;
            case AppendEntries m -> {
                int size = 1 + v(m.term()) + v(m.leaderId()) + v(m.prevLogIndex()) + v(m.prevLogTerm());
                size += v(m.entries().size());
                for (Entry entry : m.entries()) {
                    size += v(entry.term())
                            + v(entry.index())
                            + prefixed(entry.command().length());
                }
                yield size + v(m.leaderCommit()) + v(m.readContext());
            }
            case AppendEntriesReply m ->
                1
                        + v(m.term())
                        + 1
                        + v(m.matchIndex())
                        + v(m.conflictIndex())
                        + v(m.conflictTerm())
                        + v(m.readContext());
            case InstallSnapshot m ->
                1
                        + v(m.term())
                        + v(m.leaderId())
                        + v(m.lastIncludedIndex())
                        + v(m.lastIncludedTerm())
                        + prefixed(Bytes.ofUtf8(m.file()).length())
                        + v(m.offset())
                        + prefixed(m.data().length())
                        + 1;
            case InstallSnapshotReply m -> 1 + v(m.term()) + v(m.lastIncludedIndex()) + v(m.bytesStored()) + 1;
        };
    }

    private static int v(long value) {
        return VarInts.encodedLength(value);
    }

    private static int prefixed(int length) {
        return v(length) + length;
    }

    public static byte[] encode(Message message) {
        // Sized exactly, so the array written is the array returned: one allocation and no copy for a batch
        // of entries, where a writer that starts small and doubles copied it several times (ADR 0057).
        ByteWriter out = new ByteWriter(encodedSize(message));
        switch (message) {
            case RequestVote m -> {
                out.writeByte(REQUEST_VOTE);
                out.writeVarLong(m.term()).writeVarInt(m.candidateId());
                out.writeVarLong(m.lastLogIndex()).writeVarLong(m.lastLogTerm());
                out.writeByte(m.preVote() ? 1 : 0);
            }
            case RequestVoteReply m -> {
                out.writeByte(REQUEST_VOTE_REPLY);
                out.writeVarLong(m.term()).writeByte(m.granted() ? 1 : 0).writeByte(m.preVote() ? 1 : 0);
            }
            case AppendEntries m -> {
                out.writeByte(APPEND_ENTRIES);
                out.writeVarLong(m.term()).writeVarInt(m.leaderId());
                out.writeVarLong(m.prevLogIndex()).writeVarLong(m.prevLogTerm());
                out.writeVarInt(m.entries().size());
                for (Entry entry : m.entries()) {
                    out.writeVarLong(entry.term()).writeVarLong(entry.index()).writeLengthPrefixed(entry.command());
                }
                out.writeVarLong(m.leaderCommit()).writeVarLong(m.readContext());
            }
            case AppendEntriesReply m -> {
                out.writeByte(APPEND_ENTRIES_REPLY);
                out.writeVarLong(m.term()).writeByte(m.success() ? 1 : 0).writeVarLong(m.matchIndex());
                out.writeVarLong(m.conflictIndex())
                        .writeVarLong(m.conflictTerm())
                        .writeVarLong(m.readContext());
            }
            case InstallSnapshot m -> {
                out.writeByte(INSTALL_SNAPSHOT);
                out.writeVarLong(m.term()).writeVarInt(m.leaderId());
                out.writeVarLong(m.lastIncludedIndex()).writeVarLong(m.lastIncludedTerm());
                out.writeLengthPrefixed(Bytes.ofUtf8(m.file())).writeVarLong(m.offset());
                out.writeLengthPrefixed(m.data()).writeByte(m.done() ? 1 : 0);
            }
            case InstallSnapshotReply m -> {
                out.writeByte(INSTALL_SNAPSHOT_REPLY);
                out.writeVarLong(m.term()).writeVarLong(m.lastIncludedIndex()).writeVarLong(m.bytesStored());
                out.writeByte(m.done() ? 1 : 0);
            }
        }
        return out.finish();
    }

    /**
     * @throws DecodeException if the bytes are not one whole message
     */
    public static Message decode(byte[] bytes) {
        ByteReader in = new ByteReader(bytes);
        Message message;
        try {
            message = switch (in.readByte()) {
                case REQUEST_VOTE ->
                    new RequestVote(
                            in.readVarLong(), in.readVarInt(), in.readVarLong(), in.readVarLong(), readBoolean(in));
                case REQUEST_VOTE_REPLY -> new RequestVoteReply(in.readVarLong(), readBoolean(in), readBoolean(in));
                case APPEND_ENTRIES -> {
                    long term = in.readVarLong();
                    int leader = in.readVarInt();
                    long prevIndex = in.readVarLong();
                    long prevTerm = in.readVarLong();
                    int count = in.readVarInt();
                    if (count < 0 || count > in.remaining()) {
                        throw new DecodeException("bad entry count " + count);
                    }
                    List<Entry> entries = new ArrayList<>(count);
                    for (int i = 0; i < count; i++) {
                        entries.add(new Entry(in.readVarLong(), in.readVarLong(), in.readLengthPrefixed()));
                    }
                    yield new AppendEntries(
                            term, leader, prevIndex, prevTerm, entries, in.readVarLong(), in.readVarLong());
                }
                case APPEND_ENTRIES_REPLY ->
                    new AppendEntriesReply(
                            in.readVarLong(),
                            readBoolean(in),
                            in.readVarLong(),
                            in.readVarLong(),
                            in.readVarLong(),
                            in.readVarLong());
                case INSTALL_SNAPSHOT ->
                    new InstallSnapshot(
                            in.readVarLong(),
                            in.readVarInt(),
                            in.readVarLong(),
                            in.readVarLong(),
                            in.readLengthPrefixed().asUtf8(),
                            in.readVarLong(),
                            in.readLengthPrefixed(),
                            readBoolean(in));
                case INSTALL_SNAPSHOT_REPLY ->
                    new InstallSnapshotReply(in.readVarLong(), in.readVarLong(), in.readVarLong(), readBoolean(in));
                default -> throw new DecodeException("unknown message type");
            };
        } catch (IllegalArgumentException e) {
            throw new DecodeException("bad message: " + e.getMessage());
        }
        if (!in.isAtEnd()) {
            throw new DecodeException(in.remaining() + " bytes after the message");
        }
        return message;
    }

    private static boolean readBoolean(ByteReader in) {
        int b = in.readByte();
        if (b > 1) {
            throw new DecodeException("bad boolean " + b);
        }
        return b == 1;
    }
}
