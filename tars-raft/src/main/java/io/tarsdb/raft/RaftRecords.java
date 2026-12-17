package io.tarsdb.raft;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.log.LogRecord;
import java.util.ArrayList;
import java.util.List;

/**
 * The records Raft keeps in its log (design 7.2): entries and the hard state, in one append-only stream, so
 * one fsync covers both (ADR 0008).
 *
 * <pre>
 *   ENTRY       term (8 bytes), index (8 bytes), command (the rest)
 *   HARD_STATE  term (8 bytes), voted-for (4 bytes), commit index (8 bytes)
 * </pre>
 *
 * <p>Integers are little-endian. The command's first byte says what kind of command it is; an empty command
 * is a leader's no-op (ADR 0037). The commands themselves belong to the node's state machine.
 */
public final class RaftRecords {

    /** Record type of a log entry. */
    public static final int ENTRY = 1;

    /** Record type of the term, vote and commit index. */
    public static final int HARD_STATE = 2;

    /** Record type reserved for snapshots (design 7.2, milestone 7). */
    public static final int SNAPSHOT_MARK = 3;

    private RaftRecords() {}

    public static LogRecord entry(Entry entry) {
        ByteWriter out = new ByteWriter(16 + entry.command().length());
        out.writeFixed64(entry.term()).writeFixed64(entry.index()).writeBytes(entry.command());
        return new LogRecord(ENTRY, out.toBytes());
    }

    /** The index of the entry an {@link #ENTRY} record holds, without decoding its command. */
    public static long entryIndex(LogRecord record) {
        if (record.type() != ENTRY) {
            throw new IllegalArgumentException("not an entry record: type " + record.type());
        }
        ByteReader in = new ByteReader(record.payload().toByteArray());
        in.readFixed64();
        return in.readFixed64();
    }

    public static LogRecord hardState(HardState state) {
        ByteWriter out = new ByteWriter(20);
        out.writeFixed64(state.term()).writeFixed32(state.votedFor()).writeFixed64(state.commitIndex());
        return new LogRecord(HARD_STATE, out.toBytes());
    }

    /**
     * What a node's log says after replay: the last hard state written and the log as it stands.
     *
     * @param entries the log, indexes 1, 2, 3, ... with no gaps
     */
    public record Recovered(HardState hardState, List<Entry> entries) {

        public Recovered {
            entries = List.copyOf(entries);
        }

        /** A node that has never run. */
        public static Recovered empty() {
            return new Recovered(HardState.INITIAL, List.of());
        }
    }

    /** Rebuilds the state from records, oldest first, as {@link io.tarsdb.log.DurableLog#open} replays them. */
    public static final class Replay {

        private HardState hardState = HardState.INITIAL;
        private final List<Entry> entries = new ArrayList<>();

        /** Applies one record. */
        public void accept(LogRecord record) {
            try {
                ByteReader in = new ByteReader(record.payload().toByteArray());
                switch (record.type()) {
                    case ENTRY -> {
                        Entry entry = new Entry(
                                in.readFixed64(), in.readFixed64(), Bytes.ofOwned(in.readBytes(in.remaining())));
                        // design 7.4, ADR 0009: an entry at or below the last index replaces it and all after it
                        if (entry.index() > entries.size() + 1) {
                            throw new CorruptionException("entry " + entry.index() + " after " + entries.size()
                                    + " entries: a gap in the log");
                        }
                        entries.subList((int) entry.index() - 1, entries.size()).clear();
                        entries.add(entry);
                    }
                    case HARD_STATE -> {
                        HardState next = new HardState(in.readFixed64(), in.readFixed32(), in.readFixed64());
                        if (!in.isAtEnd()) {
                            throw new CorruptionException("hard state record too long");
                        }
                        if (next.term() < hardState.term()) {
                            throw new CorruptionException(
                                    "term went back from " + hardState.term() + " to " + next.term());
                        }
                        hardState = next;
                    }
                    default -> throw new CorruptionException("unknown Raft record type " + record.type());
                }
            } catch (DecodeException | IllegalArgumentException e) {
                throw new CorruptionException("unreadable Raft record: " + e.getMessage(), e);
            }
        }

        public Recovered result() {
            return new Recovered(hardState, entries);
        }
    }
}
