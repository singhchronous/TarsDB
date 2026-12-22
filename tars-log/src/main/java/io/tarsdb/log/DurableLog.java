package io.tarsdb.log;

import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.common.metrics.Histogram;
import io.tarsdb.env.Clock;
import io.tarsdb.env.Storage;
import io.tarsdb.env.Storage.WritableFile;
import io.tarsdb.env.TaskRunner;
import io.tarsdb.env.TaskRunner.Outcome;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * An append-only log of records in segment files, flushed with group commit (design 7).
 *
 * <p><b>Life cycle.</b> {@link #open} replays every record on disk through a callback, repairs a torn tail,
 * and returns a log ready for appending. {@link #append} adds a record and returns its <em>ticket</em>, a
 * number that grows by one per append. The record is durable once the {@link Listener} reports a durable
 * ticket at least that large. Until then a crash may lose it, and nobody may be told it is saved.
 *
 * <p><b>Group commit</b> (design 7.6, ADR 0024). Flushing takes milliseconds, so it happens off the event loop, in a
 * {@link TaskRunner} task, and only one flush is in flight at a time. Records appended while a flush runs
 * wait in memory and all share the next one. Under load, one fsync covers many records.
 *
 * <p><b>Threads.</b> Every public method runs on the event loop. The only code that touches the files is
 * the flush task, and only one runs at a time, so the two never share mutable state: the task gets an
 * immutable list of byte arrays to write.
 *
 * <p><b>Dropping old segments.</b> Once the records of old segments are safe elsewhere (the engine has
 * flushed them to an SSTable), the owner calls {@link #startNewSegment} to draw a line, and later {@link
 * #dropSegmentsBefore} to delete everything before it. Segments are only ever deleted from the front, oldest
 * first, so what remains is always a gap-free run (design 6.10, ADR 0026).
 *
 * <p><b>Preallocation</b> (ADR 0060). With {@link LogOptions#preallocateBytes} set, the current segment is
 * filled with zeros ahead of its records, and records are written over them. A flush then changes no file
 * length, so the disk has only the data to write. The last segment may therefore end in zeros; an older one
 * never does, because it is cut to its records before the next segment is created.
 *
 * <p><b>Failure</b> (design 7.7). If a flush fails the log stops for good: no retry, because Linux may have
 * discarded the unwritten data and a second fsync could falsely succeed. The owner is told through {@link
 * Listener#onFailure} and must stop the node.
 */
public final class DurableLog {

    /** Told when records become durable, or when the log has failed. Called on the event loop. */
    public interface Listener {

        /** Every record with a ticket up to and including {@code ticket} is now durable. */
        void onDurable(long ticket);

        /** A flush failed; the log accepts no more appends and the node must stop (design 7.7). */
        void onFailure(Exception error);
    }

    /**
     * What {@link #open} found on disk.
     *
     * @param records how many records were replayed
     * @param segments how many segment files remain
     * @param repairs a description of each repair made (a truncated torn tail, a deleted half-created
     *     segment), for the node's log output
     */
    public record Recovery(long records, int segments, List<String> repairs) {
        public Recovery {
            repairs = List.copyOf(repairs);
        }
    }

    private static final Listener NO_LISTENER = new Listener() {
        @Override
        public void onDurable(long ticket) {}

        @Override
        public void onFailure(Exception error) {}
    };

    private final TaskRunner background;
    private final LogOptions options;
    private final PlantedBugs bugs;
    private final Recovery recovery;
    private final SegmentWriter writer;

    // Event-loop state: where the next record goes and what it chains from.
    private long segmentId; // the segment the next record is appended to, or the one before the first
    private long segmentSize; // bytes that segment will hold once everything pending is written; 0 if no
    // segment exists yet (a real one always holds at least its header)
    private int chain; // checksum the next record chains from (design 7.2)

    // Records appended but not yet handed to a flush task.
    private final List<Step> steps = new ArrayList<>();
    private final ByteWriter openRecords = new ByteWriter();

    private long appended; // ticket of the last append
    private long durable; // every ticket up to here is on disk
    private boolean flushing;
    private long bytesAppended; // headers and frames, since open
    private boolean failed;
    private Listener listener = NO_LISTENER;

    // Metrics (design 16.2, ADR 0055), kept on the event loop like everything above.
    private long recordsAppended;
    private long oldestKept; // the oldest segment not yet given to a drop
    private long recordsInFlush; // records handed to the running flush
    private long flushes;
    private final Histogram recordsPerFlush = Histogram.counts();
    private final Histogram flushNanos = Histogram.latency();
    private Optional<Clock> clock = Optional.empty();
    private long flushStartedAt;

    private DurableLog(
            Storage storage,
            TaskRunner background,
            LogOptions options,
            PlantedBugs bugs,
            Recovery recovery,
            long lastSegmentId,
            long lastSegmentSize,
            long lastFileLength,
            int chain,
            long firstSegmentId) {
        this.background = background;
        this.options = options;
        this.bugs = bugs;
        this.recovery = recovery;
        this.segmentId = lastSegmentId;
        this.segmentSize = lastSegmentSize;
        this.chain = chain;
        this.writer =
                new SegmentWriter(storage, options, lastSegmentId, firstSegmentId, lastSegmentSize, lastFileLength);
        this.oldestKept = firstSegmentId;
    }

    /**
     * Opens the log in {@code options.directory()}, creating it if needed, and replays every record. The same
     * as {@link #open(Storage, TaskRunner, LogOptions, PlantedBugs, long, Consumer)} with every segment needed.
     */
    public static DurableLog open(
            Storage storage, TaskRunner background, LogOptions options, PlantedBugs bugs, Consumer<LogRecord> replay)
            throws IOException {
        return open(storage, background, options, bugs, 1, replay);
    }

    /**
     * Opens the log in {@code options.directory()}, creating it if needed, and replays every record from
     * segment {@code firstNeeded} on.
     *
     * <p>Segments numbered below {@code firstNeeded} are obsolete: their records are safe elsewhere. Any left
     * over, because a crash interrupted {@link #dropSegmentsBefore}, are deleted unread. If no segment from
     * {@code firstNeeded} on exists, the next one created is numbered {@code firstNeeded}, never lower, so a
     * new segment can never be mistaken for an obsolete one.
     *
     * @param firstNeeded the oldest segment whose records are still needed; 1 for all of them
     * @param replay receives every durable record, oldest first, before this method returns
     * @throws CorruptionException if flushed data is damaged, or a needed segment is missing; the node must
     *     refuse to start (design 7.8)
     */
    public static DurableLog open(
            Storage storage,
            TaskRunner background,
            LogOptions options,
            PlantedBugs bugs,
            long firstNeeded,
            Consumer<LogRecord> replay)
            throws IOException {
        if (firstNeeded < 1) {
            throw new IllegalArgumentException("segments are numbered from 1: " + firstNeeded);
        }
        ensureDirectory(storage, options);
        List<Long> found = new ArrayList<>();
        for (String name : storage.list(options.directory())) {
            options.parseSegmentId(name).ifPresent(found::add);
        }
        found.sort(null);
        boolean droppedObsolete = false;
        for (long id : found) {
            if (id < firstNeeded) {
                // Left over from an interrupted drop; oldest first, as in dropSegmentsBefore.
                storage.delete(options.path(id));
                droppedObsolete = true;
            }
        }
        if (droppedObsolete) {
            storage.syncDirectory(options.directory());
        }
        List<Long> ids = segmentIds(storage, options, firstNeeded);
        List<String> repairs = new ArrayList<>();
        long[] count = {0};
        Consumer<LogRecord> counting = record -> {
            count[0]++;
            replay.accept(record);
        };

        long lastId = firstNeeded - 1; // so the next segment created is numbered firstNeeded
        long lastSize = 0;
        long lastLength = 0; // the last segment's file length: past lastSize it holds only zeros
        int lastChain = 0;
        for (int i = 0; i < ids.size(); i++) {
            long id = ids.get(i);
            boolean isLast = i == ids.size() - 1;
            String path = options.path(id);
            byte[] data = readAll(storage, path);

            String badHeader = LogFormat.validateHeader(data, id);
            if (!badHeader.isEmpty()) {
                if (isLast && SegmentScanner.allZero(data, LogFormat.HEADER_BYTES)) {
                    // The crash hit while this segment was being created, before its header was flushed; its
                    // first zeros may have reached the disk (ADR 0060). No record was ever written to it, so
                    // nothing in it was relied on (ADR 0023).
                    deleteSegments(storage, options, ids, i);
                    repairs.add("deleted half-created segment " + path + " (" + badHeader + ")");
                    break;
                }
                if (bugs.isOn(PlantedBug.B13)) {
                    deleteSegments(storage, options, ids, i); // B13: treat corruption as a torn tail
                    repairs.add("B13: dropped " + path + " and later segments (" + badHeader + ")");
                    break;
                }
                throw new CorruptionException(path + ": " + badHeader);
            }

            SegmentScanner.Outcome outcome = SegmentScanner.scan(data, isLast, options.maxPayloadBytes(), counting);
            lastId = id;
            switch (outcome) {
                case SegmentScanner.Outcome.Clean clean -> {
                    lastSize = data.length;
                    lastLength = data.length;
                    lastChain = clean.chain();
                }
                case SegmentScanner.Outcome.TornTail torn
                when SegmentScanner.allZero(data, torn.validEnd()) -> {
                    // Only zeros after the last record: space written in advance (ADR 0060), or a length that
                    // reached the disk before its data. Either way the next record is written where the zeros
                    // begin, and nothing needs repairing.
                    lastSize = torn.validEnd();
                    lastLength = data.length;
                    lastChain = torn.chain();
                }
                case SegmentScanner.Outcome.TornTail torn -> {
                    // Other bytes after the last record are cut off, or a later, shorter record could leave
                    // some of them behind it.
                    truncate(storage, path, torn.validEnd());
                    repairs.add("truncated torn tail of " + path + " at byte " + torn.validEnd() + " (" + torn.reason()
                            + ", " + (data.length - torn.validEnd()) + " bytes dropped)");
                    lastSize = torn.validEnd();
                    lastLength = torn.validEnd();
                    lastChain = torn.chain();
                }
                case SegmentScanner.Outcome.Corrupt corrupt -> {
                    if (!bugs.isOn(PlantedBug.B13)) {
                        throw new CorruptionException(
                                path + " at byte " + corrupt.position() + ": " + corrupt.reason());
                    }
                    // B13 (design 13.5): mid-file corruption treated as a torn tail. Records after the
                    // damage, which may have been acknowledged, are silently thrown away.
                    deleteSegments(storage, options, ids, i + 1);
                    truncate(storage, path, corrupt.position());
                    repairs.add("B13: truncated " + path + " at corrupt byte " + corrupt.position());
                    lastSize = corrupt.position();
                    lastLength = corrupt.position();
                    lastChain = corrupt.chain();
                }
            }
            if (outcome instanceof SegmentScanner.Outcome.Corrupt) {
                break;
            }
        }

        int remaining = 0;
        for (long id : ids) {
            if (id <= lastId) {
                remaining++;
            }
        }
        Recovery recovery = new Recovery(count[0], remaining, repairs);
        long first = remaining == 0 ? lastId + 1 : ids.getFirst(); // the oldest segment that still exists
        return new DurableLog(
                storage, background, options, bugs, recovery, lastId, lastSize, lastLength, lastChain, first);
    }

    /** Who to tell about durability and failure. Set it before the first {@link #append}. */
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** What {@link #open} found and repaired. */
    public Recovery recovery() {
        return recovery;
    }

    /**
     * Appends a record. It is <em>not</em> durable when this returns: wait for {@link Listener#onDurable}
     * with a ticket at least as large as the one returned.
     *
     * @return the record's ticket
     * @throws IllegalStateException if the log has failed
     */
    public long append(LogRecord record) {
        if (failed) {
            throw new IllegalStateException("the log has stopped after a failed flush (design 7.7)");
        }
        Bytes payload = record.payload();
        if (payload.length() > options.maxPayloadBytes()) {
            throw new IllegalArgumentException(
                    "payload of " + payload.length() + " bytes exceeds the limit of " + options.maxPayloadBytes());
        }
        int frameBytes = LogFormat.frameBytes(payload.length());
        boolean currentHasRecords = segmentSize > LogFormat.HEADER_BYTES;
        if (segmentSize == 0 || (currentHasRecords && segmentSize + frameBytes > options.segmentBytes())) {
            startNextSegment();
        }
        chain = LogFormat.writeFrame(openRecords, chain, record.type(), payload);
        if (!options.groupCommit()) {
            moveOpenRecordsToSteps(); // each record its own step, so a flush can take exactly one (ADR 0061)
        }
        segmentSize += frameBytes;
        bytesAppended += frameBytes;
        appended++;
        recordsAppended++;
        flushIfIdle();
        return appended;
    }

    /** Ticket of the last record appended in this process; 0 before the first append. */
    public long lastAppended() {
        return appended;
    }

    /** Every ticket up to this one is durable. */
    public long lastDurable() {
        return durable;
    }

    /** Bytes of segment headers and record frames appended since open: what the log adds to the disk. */
    public long bytesAppended() {
        return bytesAppended;
    }

    /**
     * Times every flush with {@code clock} from now on, for {@link #flushNanos}. The time runs from handing the
     * flush to a background thread until the loop hears it finished: the writes, the fsync, and the hand-offs.
     */
    public void measureFlushesWith(Clock clock) {
        this.clock = Optional.of(clock);
    }

    /** Records appended since open. */
    public long recordsAppended() {
        return recordsAppended;
    }

    /** Flushes finished since open. */
    public long flushes() {
        return flushes;
    }

    /** How many records each flush made durable: 1 means no batching, more means group commit at work. */
    public Histogram recordsPerFlush() {
        return recordsPerFlush;
    }

    /** How long flushes took, once {@link #measureFlushesWith} was called; empty before. */
    public Histogram flushNanos() {
        return flushNanos;
    }

    /** Segment files on disk once the queued work is done: from the oldest kept to the newest. */
    public long segments() {
        return segmentId == 0 ? 0 : segmentId - oldestKept + 1;
    }

    /** True while a flush task is running; {@link #close} is valid only when this is false. */
    public boolean flushInFlight() {
        return flushing;
    }

    /** True once a flush has failed; the log then accepts no more appends. */
    public boolean isFailed() {
        return failed;
    }

    /**
     * Makes the next record go into a new segment, and returns that segment's number. Every record appended
     * before this call is in a lower-numbered segment. If the current segment holds no records yet, it is
     * already such a boundary and its number is returned.
     *
     * <p>The storage engine calls this when it freezes a memtable: once that memtable is in an SSTable,
     * every segment below the returned number is obsolete (design 6.4, 6.8).
     */
    public long startNewSegment() {
        if (failed) {
            throw new IllegalStateException("the log has stopped after a failed flush (design 7.7)");
        }
        if (segmentSize == 0 || segmentSize > LogFormat.HEADER_BYTES) {
            startNextSegment();
            flushIfIdle();
        }
        return segmentId;
    }

    /**
     * Deletes every segment numbered below {@code segment}, oldest first, in the background. The caller
     * must already have made their records durable elsewhere. A crash part-way through leaves some of them
     * behind; the next {@link #open} with {@code firstNeeded = segment} finishes the job.
     *
     * @param segment a number returned by {@link #startNewSegment}
     */
    public void dropSegmentsBefore(long segment) {
        if (segment > segmentId) {
            throw new IllegalArgumentException("segment " + segment + " does not exist yet; newest is " + segmentId);
        }
        if (failed) {
            return; // nothing more is written; the next open drops them
        }
        steps.add(new Step.DropBefore(segment));
        oldestKept = Math.max(oldestKept, segment);
        flushIfIdle();
    }

    /**
     * Closes the open segment file without flushing it. Only valid while no flush is in flight. A crash needs
     * no close: the process simply disappears.
     */
    public void close() throws IOException {
        if (flushing) {
            throw new IllegalStateException("close while a flush is in flight");
        }
        writer.close();
    }

    /** Queues the creation of the next segment; records appended after this go into it (design 7.3). */
    private void startNextSegment() {
        moveOpenRecordsToSteps();
        long next = segmentId + 1;
        byte[] header = LogFormat.header(next);
        steps.add(new Step.StartSegment(next, header));
        segmentId = next;
        segmentSize = LogFormat.HEADER_BYTES;
        bytesAppended += LogFormat.HEADER_BYTES;
        chain = LogFormat.chainSeed(header);
    }

    private void moveOpenRecordsToSteps() {
        if (openRecords.size() > 0) {
            steps.add(new Step.WriteRecords(openRecords.toByteArray()));
            openRecords.reset();
        }
    }

    /** Starts a flush of everything pending, unless one is already running (design 7.6). */
    private void flushIfIdle() {
        if (flushing || failed) {
            return;
        }
        moveOpenRecordsToSteps();
        if (steps.isEmpty()) {
            return;
        }
        List<Step> batch;
        long upTo;
        if (options.groupCommit()) {
            batch = List.copyOf(steps);
            upTo = appended;
        } else {
            // ADR 0061: only the steps up to the first record; that record is the only one this flush covers
            int end = 0;
            while (end < steps.size() && !(steps.get(end) instanceof Step.WriteRecords)) {
                end++;
            }
            boolean hasRecord = end < steps.size();
            batch = List.copyOf(steps.subList(0, hasRecord ? end + 1 : end));
            upTo = hasRecord ? durable + 1 : durable;
        }
        steps.subList(0, batch.size()).clear();
        flushing = true;
        recordsInFlush = upTo - durable;
        flushStartedAt = clock.map(Clock::nanoTime).orElse(0L);
        background.submit(
                "log flush up to " + upTo,
                () -> {
                    writer.write(batch);
                    return upTo;
                },
                outcome -> flushDone(upTo, outcome));
    }

    private void flushDone(long upTo, Outcome<Long> outcome) {
        flushing = false;
        if (outcome instanceof Outcome.Failure<Long> failure && !bugs.isOn(PlantedBug.B15)) {
            failed = true;
            listener.onFailure(failure.error());
            return;
        }
        // On success, or with planted bug B15 (design 13.5), which ignores a failed fsync and reports the
        // records durable although Linux may already have discarded them.
        flushes++;
        if (recordsInFlush > 0) { // a flush can carry only a segment start or a drop
            recordsPerFlush.record(recordsInFlush); // the group commit's batch size (design 7.6)
        }
        if (clock.isPresent()) {
            flushNanos.record(clock.get().nanoTime() - flushStartedAt);
        }
        durable = upTo;
        listener.onDurable(upTo);
        flushIfIdle();
    }

    /** Work for a flush task, built on the event loop and never changed after. */
    sealed interface Step {

        /** Seal the current segment and create segment {@code id} with these header bytes. */
        record StartSegment(long id, byte[] header) implements Step {}

        /** Append these framed records to the current segment. */
        record WriteRecords(byte[] bytes) implements Step {}

        /** Delete every segment numbered below {@code segment}, oldest first. */
        record DropBefore(long segment) implements Step {}
    }

    /** The file side of the log. Used only inside flush tasks, one at a time. */
    private static final class SegmentWriter {

        private final Storage storage;
        private final LogOptions options;
        private long segmentId;
        private long oldestSegment; // the oldest segment that still exists
        private WritableFile file; // null until the first write of this process
        private long position; // where the next record goes in the current segment
        private long zeroedEnd; // the current segment's length: from position to here it holds zeros

        SegmentWriter(
                Storage storage,
                LogOptions options,
                long segmentId,
                long oldestSegment,
                long position,
                long fileLength) {
            this.storage = storage;
            this.options = options;
            this.segmentId = segmentId;
            this.oldestSegment = oldestSegment;
            this.position = position;
            this.zeroedEnd = fileLength;
        }

        void write(List<Step> batch) throws IOException {
            boolean wroteRecords = false;
            for (Step step : batch) {
                switch (step) {
                    case Step.StartSegment start -> startSegment(start);
                    case Step.WriteRecords records -> {
                        writeRecords(records.bytes());
                        wroteRecords = true;
                    }
                    case Step.DropBefore drop -> dropBefore(drop.segment());
                }
            }
            if (wroteRecords) {
                currentFile().sync(false); // data and file length: all an append needs (design 7.6)
            }
        }

        /**
         * Writes records at the current position. If they reach past the zeros, this flush grows the file
         * anyway, so it also writes the next zeros: the following flushes then grow nothing (ADR 0060).
         */
        private void writeRecords(byte[] bytes) throws IOException {
            WritableFile current = currentFile();
            current.writeAt(position, bytes, 0, bytes.length);
            position += bytes.length;
            if (position > zeroedEnd) {
                zeroedEnd = position;
                zeroAhead(current);
            }
        }

        /**
         * Fills the segment with zeros from its end to {@code preallocateBytes} past the current position, but
         * not past {@code segmentBytes}, where the next segment starts anyway.
         */
        private void zeroAhead(WritableFile current) throws IOException {
            long target = Math.min(position + options.preallocateBytes(), options.segmentBytes());
            if (target > zeroedEnd) {
                current.writeAt(zeroedEnd, new byte[(int) (target - zeroedEnd)], 0, (int) (target - zeroedEnd));
                zeroedEnd = target;
            }
        }

        private void dropBefore(long segment) throws IOException {
            // Oldest first, with the directory flushed after each, so a crash leaves a gap-free run behind.
            while (oldestSegment < segment) {
                storage.delete(options.path(oldestSegment));
                storage.syncDirectory(options.directory());
                oldestSegment++;
            }
        }

        private void startSegment(Step.StartSegment start) throws IOException {
            if (file != null || zeroedEnd > position) {
                // Seal the old segment before the new one exists. Replay treats any damage in an older
                // segment as corruption (design 7.8), which is only fair if older segments are fully flushed,
                // and a zero tail too, so the zeros written in advance are cut off first (ADR 0060).
                WritableFile old = currentFile();
                if (zeroedEnd > position) {
                    old.truncate(position);
                }
                old.sync(false);
                old.close();
                file = null;
            }
            // Design 7.3: write the header, flush the file, flush the directory, and only then rely on it.
            WritableFile created = storage.create(options.path(start.id()));
            file = created;
            segmentId = start.id();
            created.write(start.header());
            position = start.header().length;
            zeroedEnd = position;
            zeroAhead(created);
            created.sync(true);
            storage.syncDirectory(options.directory());
        }

        private WritableFile currentFile() throws IOException {
            if (file == null) {
                file = storage.openAppend(options.path(segmentId)); // the last segment found at recovery
            }
            return file;
        }

        void close() throws IOException {
            if (file != null) {
                file.close();
                file = null;
            }
        }
    }

    // ---- Recovery helpers ------------------------------------------------------------------------------

    private static void ensureDirectory(Storage storage, LogOptions options) throws IOException {
        if (!storage.exists(options.directory())) {
            storage.createDirectory(options.directory());
            storage.syncDirectory(options.parentDirectory()); // design 4.1: a new name is durable only now
        }
    }

    /**
     * Segment ids found in the directory, ascending, checked to have no gap and to start at {@code
     * firstNeeded} (or be empty).
     */
    private static List<Long> segmentIds(Storage storage, LogOptions options, long firstNeeded) throws IOException {
        List<Long> ids = new ArrayList<>();
        for (String name : storage.list(options.directory())) {
            options.parseSegmentId(name).ifPresent(ids::add);
        }
        ids.sort(null);
        if (!ids.isEmpty() && ids.getFirst() != firstNeeded) {
            // Segment firstNeeded was created and flushed before any later one, so if a later one exists,
            // it must too.
            throw new CorruptionException("log segment " + options.path(firstNeeded) + " is missing; found " + ids);
        }
        for (int i = 1; i < ids.size(); i++) {
            if (ids.get(i) != ids.get(i - 1) + 1) {
                // Segments are created in order and only ever deleted from the front, so a gap means a
                // segment whose records were relied on has disappeared.
                throw new CorruptionException(
                        "log segment " + options.path(ids.get(i - 1) + 1) + " is missing; found " + ids);
            }
        }
        return ids;
    }

    private static byte[] readAll(Storage storage, String path) throws IOException {
        try (Storage.ReadableFile file = storage.openRead(path)) {
            long size = file.size();
            if (size > Integer.MAX_VALUE - 8) {
                throw new CorruptionException(path + " is too large for a segment: " + size + " bytes");
            }
            byte[] data = new byte[(int) size];
            int position = 0;
            while (position < data.length) {
                int read = file.read(position, data, position, data.length - position);
                if (read <= 0) {
                    throw new IOException(path + ": unexpected end of file at byte " + position);
                }
                position += read;
            }
            return data;
        }
    }

    /** Cuts a torn tail off and flushes the new length, so the next appends start from valid data. */
    private static void truncate(Storage storage, String path, long size) throws IOException {
        try (WritableFile file = storage.openAppend(path)) {
            file.truncate(size);
            file.sync(false);
        }
    }

    /**
     * Deletes segments {@code ids[from]} onwards, newest first, so that a crash part-way through leaves a
     * gap-free run of segments behind.
     */
    private static void deleteSegments(Storage storage, LogOptions options, List<Long> ids, int from)
            throws IOException {
        for (int i = ids.size() - 1; i >= from; i--) {
            storage.delete(options.path(ids.get(i)));
            storage.syncDirectory(options.directory());
        }
    }
}
