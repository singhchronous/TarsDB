package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Storage;
import io.tarsdb.env.TaskRunner;
import io.tarsdb.env.TaskRunner.Outcome;
import io.tarsdb.log.DurableLog;
import io.tarsdb.log.LogOptions;
import io.tarsdb.log.LogRecord;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The storage engine in standalone mode: a write-ahead log, memtables, and SSTables recorded in a manifest
 * (design 6).
 *
 * <p><b>Writing.</b> A write is appended to the log, then applied to the active memtable, so a read sees it
 * at once. It is <em>durable</em> only when the log's group commit has flushed it; the {@link
 * DurabilityListener} reports that, and only then may anyone be told the write is saved (design 4.1).
 *
 * <p><b>Flushing</b> (design 6.3). When the active memtable reaches its size limit it is <em>frozen</em>:
 * it becomes read-only and a new one takes its place. At that moment the log starts a new segment, so every
 * write in the frozen memtable lies in older segments (ADR 0026). A background {@link FlushJob} writes the frozen
 * memtable to a level-0 SSTable and records it in the manifest. Once that is durable, the older log segments
 * hold nothing that is not also in an SSTable, and are deleted.
 *
 * <p><b>Reading</b> (design 6.6). The active memtable, then frozen memtables newest first, then level-0
 * files newest first, then each deeper level. The first layer that knows the key answers, whether with a
 * value or with a tombstone.
 *
 * <p><b>Opening</b> (design 6.10). Read the manifest; check every live file exists with the recorded size;
 * delete orphans; start a fresh manifest; replay the log from the recorded log number into a fresh memtable.
 *
 * <p><b>Threads.</b> Every public method runs on the event loop. One background job (a flush) runs at a time
 * and touches only its new file and the manifest; its result is installed on the event loop.
 *
 * <p>Under Raft (milestone 5, ADR 0007) the engine's log is switched off, because the Raft log already holds every
 * command (design 6.4). Compaction and back-pressure arrive in milestone 3.
 */
public final class LsmEngine implements KvEngine {

    /** Told when writes become durable, or when the engine must stop. Called on the event loop. */
    public interface DurabilityListener {

        /** Every write with a sequence up to and including {@code sequence} is durable. */
        void onDurable(long sequence);

        /** A log flush or a background job failed; the engine refuses further writes and the node must stop. */
        void onFailure(Exception error);
    }

    /**
     * Engine settings. The simulator uses tiny values so that flushes, block boundaries, cache evictions and
     * manifest switches happen constantly (design 12.8).
     *
     * @param directory the engine's directory inside the data directory (design 11.3)
     * @param logSegmentBytes size at which the log starts a new segment
     * @param memtableBytes size at which the active memtable is frozen and flushed (design 6.3)
     * @param blockBytes target size of an SSTable data block (design 6.5)
     * @param blockCacheBytes byte budget of the block cache (design 6.6)
     * @param tableCacheFiles most SSTables kept open (design 6.6)
     * @param manifestBytes size past which the next flush starts a new manifest (ADR 0028)
     */
    public record Options(
            String directory,
            long logSegmentBytes,
            long memtableBytes,
            int blockBytes,
            long blockCacheBytes,
            int tableCacheFiles,
            long manifestBytes) {

        public Options {
            if (memtableBytes < 1
                    || blockBytes < 1
                    || blockCacheBytes < 0
                    || tableCacheFiles < 1
                    || manifestBytes < 1) {
                throw new IllegalArgumentException("impossible engine options");
            }
        }

        /** Production defaults (design 6.3, 6.5, 6.6; ADR 0028). */
        public static Options defaults() {
            return new Options("engine", 64L << 20, 16L << 20, 4 << 10, 64L << 20, 500, 4L << 20);
        }
    }

    private static final DurabilityListener NO_LISTENER = new DurabilityListener() {
        @Override
        public void onDurable(long sequence) {}

        @Override
        public void onFailure(Exception error) {}
    };

    /** A write waiting for its log record to be flushed. */
    private record PendingWrite(long ticket, long sequence) {}

    /**
     * A memtable waiting to be flushed.
     *
     * @param lastSequence the newest write in it
     * @param logNumber the log segment started when it was frozen; every write in it is in older segments
     */
    private record Frozen(Memtable memtable, long lastSequence, long logNumber) {}

    /** What {@link #open} rebuilt, handed to the constructor. */
    private record Recovered(
            DurableLog log,
            Memtable memtable,
            Version version,
            Manifest.Writer manifest,
            long lastSequence,
            List<String> notes) {}

    private final TaskRunner background;
    private final Options options;
    private final Storage.Lock lock;
    private final DurableLog log;
    private final FlushJob flushJob;
    private final TableCache tables;
    private final List<String> openNotes;

    private Memtable active;
    private final ArrayDeque<Frozen> frozen = new ArrayDeque<>(); // newest first
    private Version version;
    private Manifest.Writer manifest; // handed to the running job; never used while one runs
    private long nextFileNumber;
    private boolean jobRunning;
    private long flushes;

    private final ArrayDeque<PendingWrite> notYetDurable = new ArrayDeque<>();
    private long lastSequence;
    private long durableSequence;
    private boolean failed;
    private DurabilityListener listener = NO_LISTENER;

    private LsmEngine(
            Storage storage,
            TaskRunner background,
            Options options,
            PlantedBugs bugs,
            Storage.Lock lock,
            Recovered recovered) {
        this.background = background;
        this.options = options;
        this.lock = lock;
        this.log = recovered.log();
        this.active = recovered.memtable();
        this.version = recovered.version();
        this.manifest = recovered.manifest();
        this.nextFileNumber = recovered.version().nextFileNumber();
        this.lastSequence = recovered.lastSequence();
        this.durableSequence = recovered.lastSequence(); // what recovery found is on disk
        this.openNotes = List.copyOf(recovered.notes());
        this.flushJob = new FlushJob(storage, options.directory(), options.blockBytes(), bugs);
        this.tables = new TableCache(
                storage, options.directory(), new BlockCache(options.blockCacheBytes()), options.tableCacheFiles());
    }

    /**
     * Opens the engine, recovering every write that survived the last crash (design 6.10).
     *
     * @throws CorruptionException if flushed data is damaged or a live file is missing; the node must
     *     refuse to start
     */
    public static LsmEngine open(Storage storage, TaskRunner background, Options options, PlantedBugs bugs)
            throws IOException {
        String directory = options.directory();
        if (!storage.exists(directory)) {
            storage.createDirectory(directory);
            storage.syncDirectory("");
        }
        Storage.Lock lock = storage.lock(directory + "/" + FileNames.LOCK);
        Manifest.Writer manifest = null;
        try {
            List<String> notes = new ArrayList<>();

            // 1. Read CURRENT and the manifest it names.
            Optional<Manifest.Recovered> recovered = Manifest.recover(storage, directory);
            Version version;
            if (recovered.isPresent()) {
                version = recovered.get().version();
                recovered.get().tornTail().ifPresent(torn -> notes.add("ignored torn manifest edit: " + torn));
            } else {
                version = Version.empty();
                for (String name : storage.list(directory)) {
                    if (name.endsWith(FileNames.LOG_SUFFIX)
                            || FileNames.parseTable(name).isPresent()) {
                        // CURRENT is made durable before the first log segment or SSTable is created.
                        throw new CorruptionException(directory + "/" + FileNames.CURRENT
                                + " is missing, but data files exist (" + name + ")");
                    }
                }
            }

            // 2. Every file the version names must exist with the recorded size.
            for (FileMeta file : version.allFiles()) {
                String path = directory + "/" + file.fileName();
                if (!storage.exists(path)) {
                    throw new CorruptionException("live SSTable " + path + " is missing");
                }
                long size = storage.size(path);
                if (size != file.size()) {
                    throw new CorruptionException(
                            "live SSTable " + path + " is " + size + " bytes; the manifest says " + file.size());
                }
            }

            // 3. Delete orphans: files the version does not name, left by a crash mid-flush or mid-switch.
            OptionalLong keepManifest =
                    recovered.isPresent() ? OptionalLong.of(recovered.get().manifestNumber()) : OptionalLong.empty();
            deleteOrphans(storage, directory, version, keepManifest, notes);

            // Start a fresh manifest, so the old one, whose end a crash may have torn, is never appended to.
            long manifestNumber = version.nextFileNumber();
            version = version.withNextFileNumber(manifestNumber + 1);
            manifest = Manifest.create(storage, directory, manifestNumber, version);
            if (keepManifest.isPresent()) {
                storage.delete(directory + "/" + FileNames.manifest(keepManifest.getAsLong()));
                storage.syncDirectory(directory);
            }

            // 4. Replay the log from the recorded log number into a fresh memtable.
            Memtable memtable = new TreeMemtable();
            long[] last = {version.flushedSequence()};
            LogOptions logOptions = new LogOptions(
                    directory,
                    FileNames.LOG_SUFFIX,
                    options.logSegmentBytes(),
                    WriteBatch.MAX_VALUE_BYTES + (64 << 10));
            DurableLog log = DurableLog.open(storage, background, logOptions, bugs, version.logNumber(), record -> {
                WalRecords.Decoded decoded = decode(record);
                // Segments from the log number on hold only writes newer than the flushed sequence: the
                // segment boundary was drawn when the flushed memtable was frozen.
                if (decoded.sequence() <= last[0] || decoded.sequence() > InternalKey.MAX_SEQUENCE) {
                    throw new CorruptionException("log sequence " + decoded.sequence() + " does not follow " + last[0]);
                }
                memtable.apply(decoded.batch(), decoded.sequence());
                last[0] = decoded.sequence();
            });

            LsmEngine engine = new LsmEngine(
                    storage,
                    background,
                    options,
                    bugs,
                    lock,
                    new Recovered(log, memtable, version, manifest, last[0], notes));
            log.setListener(engine.new LogListener());
            return engine;
        } catch (IOException | RuntimeException e) {
            // Refusing to start: let go of the directory.
            if (manifest != null) {
                manifest.close();
            }
            lock.close();
            throw e;
        }
    }

    private static void deleteOrphans(
            Storage storage, String directory, Version version, OptionalLong keepManifest, List<String> notes)
            throws IOException {
        List<Long> live = new ArrayList<>();
        for (FileMeta file : version.allFiles()) {
            live.add(file.number());
        }
        boolean deleted = false;
        for (String name : storage.list(directory)) {
            OptionalLong table = FileNames.parseTable(name);
            OptionalLong manifestNumber = FileNames.parseManifest(name);
            boolean orphan = (table.isPresent() && !live.contains(table.getAsLong()))
                    || (manifestNumber.isPresent() && !manifestNumber.equals(keepManifest))
                    || name.endsWith(FileNames.TEMP_SUFFIX);
            if (orphan) {
                storage.delete(directory + "/" + name);
                notes.add("deleted orphan " + name);
                deleted = true;
            }
        }
        if (deleted) {
            storage.syncDirectory(directory);
        }
    }

    /** Who to tell when writes become durable. */
    public void setDurabilityListener(DurabilityListener listener) {
        this.listener = listener;
    }

    @Override
    public void write(WriteBatch batch, long sequence) {
        if (failed) {
            throw new IllegalStateException("the engine has stopped after a failure (design 7.7)");
        }
        if (sequence <= lastSequence || sequence > InternalKey.MAX_SEQUENCE) {
            throw new IllegalArgumentException("sequence " + sequence + " must follow " + lastSequence);
        }
        // Write-ahead: the log first, then the memtable (design 4.3).
        long ticket = log.append(new LogRecord(WalRecords.WRITE_BATCH, WalRecords.encode(sequence, batch)));
        active.apply(batch, sequence);
        lastSequence = sequence;
        notYetDurable.addLast(new PendingWrite(ticket, sequence));
        if (active.approximateBytes() >= options.memtableBytes()) {
            freeze();
        }
    }

    /** Makes the active memtable read-only, starts a new one, and schedules the flush (design 6.3). */
    private void freeze() {
        long logNumber = log.startNewSegment(); // every write in the frozen memtable is in older segments
        frozen.addFirst(new Frozen(active, lastSequence, logNumber));
        active = new TreeMemtable();
        maybeStartFlush();
    }

    /** Starts flushing the oldest frozen memtable, unless a job is already running. */
    private void maybeStartFlush() {
        if (jobRunning || failed || frozen.isEmpty()) {
            return;
        }
        Frozen oldest = frozen.peekLast();
        long fileNumber = nextFileNumber++;
        OptionalLong newManifest =
                manifest.size() >= options.manifestBytes() ? OptionalLong.of(nextFileNumber++) : OptionalLong.empty();
        FlushJob.Input input = new FlushJob.Input(
                oldest.memtable(),
                fileNumber,
                oldest.logNumber(),
                oldest.lastSequence(),
                nextFileNumber,
                version,
                manifest,
                newManifest);
        jobRunning = true;
        background.submit(
                "flush " + FileNames.table(fileNumber),
                () -> flushJob.run(input),
                outcome -> flushDone(oldest, outcome));
    }

    private void flushDone(Frozen flushed, Outcome<FlushJob.Result> outcome) {
        jobRunning = false;
        switch (outcome) {
            case Outcome.Failure<FlushJob.Result> failure -> {
                // Most likely a failed fsync, which may have lost data the manifest now relies on: stop
                // for good (design 7.7). Recovery decides what survived.
                failed = true;
                listener.onFailure(failure.error());
            }
            case Outcome.Success<FlushJob.Result> success -> {
                FlushJob.Result result = success.value();
                if (frozen.peekLast() != flushed) {
                    throw new IllegalStateException("flushes must complete oldest first");
                }
                version = result.version();
                manifest = result.manifest();
                frozen.removeLast();
                flushes++;
                // Step 5 of the ordering rule: the SSTable is recorded, so the old segments may go.
                log.dropSegmentsBefore(version.logNumber());
                maybeStartFlush();
            }
        }
    }

    @Override
    public Optional<Bytes> get(Bytes key) throws IOException {
        return switch (lookup(key)) {
            case Lookup.Value value -> Optional.of(value.value());
            case Lookup.Tombstone _, Lookup.Missing _ -> Optional.empty();
        };
    }

    /** design 6.6: newest layer first; the first that knows the key decides. */
    private Lookup lookup(Bytes key) throws IOException {
        Lookup found = active.get(key);
        if (!(found instanceof Lookup.Missing)) {
            return found;
        }
        for (Frozen memtable : frozen) { // newest first
            found = memtable.memtable().get(key);
            if (!(found instanceof Lookup.Missing)) {
                return found;
            }
        }
        for (FileMeta file : version.files(0)) { // newest first; ranges overlap
            if (Version.covers(file, key)) {
                found = tables.get(file).get(key);
                if (!(found instanceof Lookup.Missing)) {
                    return found;
                }
            }
        }
        for (int level = 1; level < Version.LEVELS; level++) {
            Optional<FileMeta> file = fileCovering(version.files(level), key);
            if (file.isPresent()) {
                found = tables.get(file.get()).get(key);
                if (!(found instanceof Lookup.Missing)) {
                    return found;
                }
            }
        }
        return new Lookup.Missing();
    }

    /** In a level with disjoint ranges, sorted by key: binary search for the one file that could hold it. */
    private static Optional<FileMeta> fileCovering(List<FileMeta> files, Bytes key) {
        int low = 0;
        int high = files.size() - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            FileMeta file = files.get(middle);
            if (file.largest().userKey().compareTo(key) < 0) {
                low = middle + 1;
            } else if (file.smallest().userKey().compareTo(key) > 0) {
                high = middle - 1;
            } else {
                return Optional.of(file);
            }
        }
        return Optional.empty();
    }

    /**
     * An ordered scan of the engine as it is now; later writes are invisible to it (ADR 0029). Files are
     * never deleted in milestone 2, so a scan may be kept across flushes. Milestone 3's compaction deletes
     * files, and must then keep alive the files an open scan reads.
     */
    @Override
    public KvIterator iterator() {
        List<InternalIterator> sources = new ArrayList<>();
        sources.add(new MemtableIterator(active));
        for (Frozen memtable : frozen) {
            sources.add(new MemtableIterator(memtable.memtable()));
        }
        for (FileMeta file : version.allFiles()) {
            sources.add(new TableIterator(tables, file));
        }
        return new SnapshotIterator(new MergingIterator(sources), lastSequence);
    }

    @Override
    public long lastSequence() {
        return lastSequence;
    }

    @Override
    public long flushedSequence() {
        return version.flushedSequence();
    }

    /** Every write up to this sequence is durable. */
    public long durableSequence() {
        return durableSequence;
    }

    /** What the log found and repaired at open. */
    public DurableLog.Recovery recovery() {
        return log.recovery();
    }

    /** What else open did: orphans deleted, a torn manifest edit ignored. */
    public List<String> openNotes() {
        return openNotes;
    }

    /** Flushes completed since open. */
    public long flushesCompleted() {
        return flushes;
    }

    /** True while a flush is running in the background. */
    public boolean flushInFlight() {
        return jobRunning;
    }

    /** Number of live SSTables. */
    public int liveTables() {
        return version.allFiles().size();
    }

    /**
     * Closes the files. Writes not yet durable may be lost, exactly as in a crash. Only valid while no
     * background work is in flight.
     */
    @Override
    public void close() throws IOException {
        if (jobRunning) {
            throw new IllegalStateException("close while a flush is in flight");
        }
        log.close();
        manifest.close();
        tables.close();
        lock.close();
    }

    private static WalRecords.Decoded decode(LogRecord record) {
        if (record.type() != WalRecords.WRITE_BATCH) {
            throw new CorruptionException("unknown engine log record type " + record.type());
        }
        try {
            return WalRecords.decode(record.payload());
        } catch (DecodeException | IllegalArgumentException e) {
            // The record passed its checksum, so these bytes are what was written: a format bug, not a
            // torn write. Refusing to start is the only safe answer.
            throw new CorruptionException("unreadable write batch in the engine log", e);
        }
    }

    /** Turns the log's tickets back into sequence numbers. */
    private final class LogListener implements DurableLog.Listener {

        @Override
        public void onDurable(long ticket) {
            long newest = durableSequence;
            while (!notYetDurable.isEmpty() && notYetDurable.peekFirst().ticket() <= ticket) {
                newest = notYetDurable.removeFirst().sequence();
            }
            if (newest != durableSequence) {
                durableSequence = newest;
                listener.onDurable(newest);
            }
        }

        @Override
        public void onFailure(Exception error) {
            failed = true;
            listener.onFailure(error);
        }
    }
}
