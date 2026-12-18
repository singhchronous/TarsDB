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
 *   ENTRY          term (8 bytes), index (8 bytes), command (the rest)
 *   HARD_STATE     term (8 bytes), voted-for (4 bytes), commit index (8 bytes)
 *   SNAPSHOT_MARK  index (8 bytes), term (8 bytes)
 * </pre>
 *
 * <p>A SNAPSHOT_MARK says the storage engine holds everything up to its index, so the log logically starts
 * after it (design 7.2, 10.2). Entries at or below the mark are dropped at replay, and the mark's term is
 * what the prevLogTerm check needs for the entry just before the first one kept. If the log held an entry
 * at the mark's index with a different term, the entries after it belonged to a history the snapshot
 * replaced, and they are dropped too (design 10.5, step 3).
 *
 * <p>Integers are little-endian. The command's first byte says what kind of command it is; an empty command
 * is a leader's no-op (ADR 0037). The commands themselves belong to the node's state machine.
 */
public final class RaftRecords {

    /** Record type of a log entry. */
    public static final int ENTRY = 1;

    /** Record type of the term, vote and commit index. */
    public static final int HARD_STATE = 2;

    /** Record type of a snapshot mark: the log starts after its index (design 7.2, 10.2). */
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

    public static LogRecord snapshotMark(long index, long term) {
        ByteWriter out = new ByteWriter(16);
        out.writeFixed64(index).writeFixed64(term);
        return new LogRecord(SNAPSHOT_MARK, out.toBytes());
    }

    /**
     * What a node's log says after replay: the last hard state written, the snapshot point, and the log after
     * it.
     *
     * @param snapshotIndex every entry up to here is in the storage engine and gone from the log; 0 if none
     * @param snapshotTerm the term of the entry at {@code snapshotIndex}; 0 if none
     * @param entries the log after the snapshot point, indexes {@code snapshotIndex + 1}, {@code + 2}, ...
     *     with no gaps
     */
    public record Recovered(HardState hardState, long snapshotIndex, long snapshotTerm, List<Entry> entries) {

        public Recovered {
            entries = List.copyOf(entries);
            if ((snapshotIndex == 0) != (snapshotTerm == 0) || snapshotIndex < 0) {
                throw new IllegalArgumentException("snapshot point " + snapshotIndex + "/" + snapshotTerm);
            }
            for (int i = 0; i < entries.size(); i++) {
                if (entries.get(i).index() != snapshotIndex + 1 + i) {
                    throw new IllegalArgumentException("entry " + entries.get(i).index() + " at position " + i
                            + " after snapshot " + snapshotIndex);
                }
            }
        }

        /** A log with no snapshot point. */
        public Recovered(HardState hardState, List<Entry> entries) {
            this(hardState, 0, 0, entries);
        }

        /** A node that has never run. */
        public static Recovered empty() {
            return new Recovered(HardState.INITIAL, List.of());
        }

        /**
         * This log after installing a snapshot as of {@code index} and {@code term}, by the rule of design
         * 10.5, step 3, which the core applies too: entries after it are kept only if the entry at
         * {@code index} has the same term. Used at startup to finish an install a crash interrupted.
         */
        public Recovered afterInstall(long index, long term) {
            if (index <= snapshotIndex) {
                return this; // the mark was written before the crash
            }
            long last = snapshotIndex + entries.size();
            boolean same = index <= last
                    && entries.get((int) (index - snapshotIndex - 1)).term() == term;
            List<Entry> kept = same ? entries.subList((int) (index - snapshotIndex), entries.size()) : List.of();
            return new Recovered(hardState, index, term, kept);
        }

        /** The last index the log holds, or the snapshot point if it holds no entry after it. */
        public long lastIndex() {
            return snapshotIndex + entries.size();
        }
    }

    /**
     * Rebuilds the state from records, oldest first, as {@link io.tarsdb.log.DurableLog#open} replays them.
     *
     * <p>Segments wholly at or below a durable snapshot mark may have been deleted (ADR 0049), so the first
     * entries replayed may start anywhere; a later mark then says where the log really starts. Without any
     * mark, the log must start at index 1.
     */
    public static final class Replay {

        private HardState hardState = HardState.INITIAL;
        private final List<Entry> entries = new ArrayList<>(); // indexes first, first + 1, ...
        private long first = 1;
        private long snapshotIndex;
        private long snapshotTerm;
        private boolean marked;

        /** Applies one record. */
        public void accept(LogRecord record) {
            try {
                ByteReader in = new ByteReader(record.payload().toByteArray());
                switch (record.type()) {
                    case ENTRY -> {
                        Entry entry = new Entry(
                                in.readFixed64(), in.readFixed64(), Bytes.ofOwned(in.readBytes(in.remaining())));
                        entry(entry);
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
                    case SNAPSHOT_MARK -> {
                        long index = in.readFixed64();
                        long term = in.readFixed64();
                        if (!in.isAtEnd() || index < 1 || term < 1) {
                            throw new CorruptionException("bad snapshot mark " + index + "/" + term);
                        }
                        mark(index, term);
                    }
                    default -> throw new CorruptionException("unknown Raft record type " + record.type());
                }
            } catch (DecodeException | IllegalArgumentException e) {
                throw new CorruptionException("unreadable Raft record: " + e.getMessage(), e);
            }
        }

        private long last() {
            return first + entries.size() - 1;
        }

        private void entry(Entry entry) {
            long index = entry.index();
            if (marked && index <= snapshotIndex) {
                throw new CorruptionException("entry " + index + " at or below the snapshot at " + snapshotIndex);
            }
            if (entries.isEmpty()) {
                // ADR 0049: after the first mark of a log whose older segments were deleted, entries up to the
                // deleted segments' last one are missing. A later mark must cover them; result() checks it.
                first = index;
            } else if (index > last() + 1) {
                throw new CorruptionException("entry " + index + " after entry " + last() + ": a gap in the log");
            } else if (index < first) {
                entries.clear(); // design 7.4, ADR 0009: it replaces everything held
                first = index;
            } else {
                // design 7.4, ADR 0009: an entry at or below the last index replaces it and all after it
                entries.subList((int) (index - first), entries.size()).clear();
            }
            entries.add(entry);
        }

        private void mark(long index, long term) {
            if (marked && index < snapshotIndex) {
                throw new CorruptionException("snapshot went back from " + snapshotIndex + " to " + index);
            }
            boolean holdsIndex = !entries.isEmpty() && index >= first && index <= last();
            if (holdsIndex && entries.get((int) (index - first)).term() != term) {
                entries.clear(); // design 10.5, step 3: a different history; nothing after it is kept
            } else if (!entries.isEmpty() && index >= first) {
                entries.subList(0, (int) Math.min(entries.size(), index - first + 1))
                        .clear();
            }
            // Otherwise every entry held is after the mark, perhaps with missing ones between (ADR 0049). The
            // term at the mark is then unknown, and the entries are kept: the node held them when it wrote the
            // mark, and if it had dropped them for a snapshot of another history, the entries it wrote next, or
            // a later mark, replace them.
            snapshotIndex = index;
            snapshotTerm = term;
            marked = true;
            if (entries.isEmpty()) {
                first = index + 1;
            } else {
                first = Math.max(first, index + 1);
            }
        }

        /**
         * @throws CorruptionException if the log does not start at index 1 or just after a snapshot mark
         */
        public Recovered result() {
            if (!marked && !entries.isEmpty() && first != 1) {
                throw new CorruptionException("the log starts at entry " + first + " with no snapshot mark before it");
            }
            if (marked && !entries.isEmpty() && first != snapshotIndex + 1) {
                throw new CorruptionException("entries " + (snapshotIndex + 1) + " to " + (first - 1)
                        + " are missing after the snapshot at " + snapshotIndex + ": a gap in the log");
            }
            return new Recovered(hardState, snapshotIndex, snapshotTerm, entries);
        }
    }
}
