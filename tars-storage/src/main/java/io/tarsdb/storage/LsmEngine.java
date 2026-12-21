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
import java.util.TreeMap;
import java.util.function.Consumer;

/**
 * The storage engine in standalone mode: a write-ahead log, memtables, and SSTables in levels, recorded in a
 * manifest (design 6).
 *
 * <p><b>Writing.</b> A write is appended to the log, then applied to the active memtable, so a read sees it
 * at once. It is <em>durable</em> only when the log's group commit has flushed it; the {@link Listener}
 * reports that, and only then may anyone be told the write is saved (design 4.1).
 *
 * <p><b>Flushing</b> (design 6.3). When the active memtable reaches its size limit it is <em>frozen</em>:
 * it becomes read-only and a new one takes its place. At that moment the log starts a new segment, so every
 * write in the frozen memtable lies in older segments (ADR 0026). A background {@link FlushJob} writes the
 * frozen memtable to a level-0 SSTable and records it in the manifest. Once that is durable, the older log
 * segments hold nothing that is not also in an SSTable, and are deleted.
 *
 * <p><b>Compacting</b> (design 6.7). When a level grows past its limit, a background {@link CompactionJob}
 * merges some of its files into the level below and records the swap in the manifest. The replaced files are
 * deleted afterwards, once no open scan reads them (ADR 0033).
 *
 * <p><b>Back-pressure</b> (design 6.11). If writes outrun flushing and compaction, {@link #writeStall} asks
 * the caller to slow down or stop, and the listener hears each change.
 *
 * <p><b>Reading</b> (design 6.6). The active memtable, then frozen memtables newest first, then level-0
 * files newest first, then each deeper level. The first layer that knows the key answers, whether with a
 * value or with a tombstone.
 *
 * <p><b>Opening</b> (design 6.10). Read the manifest; check every live file exists with the recorded size;
 * delete orphans; start a fresh manifest; replay the log from the recorded log number into a fresh memtable.
 *
 * <p><b>Threads.</b> Every public method runs on the event loop. One background job, a flush or a
 * compaction, runs at a time, flushes first (ADR 0028, ADR 0034); it touches only its new files and the
 * manifest, and its result is installed on the event loop. Deleting replaced files is a separate small task.
 *
 * <p><b>Under Raft</b> (ADR 0007) the engine's log is switched off ({@link Options#writeAheadLog}), because
 * the Raft log already holds every command (design 6.4). A write is then durable only once its memtable is
 * flushed, the listener hears of it at that point, and open recovers exactly the flushed writes: the node
 * re-applies Raft entries after {@link #flushedSequence()}.
 */
public final class LsmEngine implements KvEngine {

    /** Told when writes become durable, when the engine must stop, and when back-pressure changes. */
    public interface Listener {

        /** Every write with a sequence up to and including {@code sequence} is durable. */
        void onDurable(long sequence);

        /** A log flush or a background job failed; the engine refuses further writes and the node must stop. */
        void onFailure(Exception error);

        /** {@link #writeStall} changed to {@code stall} (design 6.11). */
        default void onWriteStall(WriteStall stall) {}
    }

    /**
     * Engine settings. The simulator uses tiny values so that flushes, compactions, block boundaries, cache
     * evictions and manifest switches happen constantly (design 12.8).
     *
     * @param directory the engine's directory inside the data directory (design 11.3)
     * @param logSegmentBytes size at which the log starts a new segment
     * @param memtableBytes size at which the active memtable is frozen and flushed (design 6.3)
     * @param blockBytes target size of an SSTable data block (design 6.5)
     * @param blockCacheBytes byte budget of the block cache (design 6.6)
     * @param tableCacheFiles most SSTables kept open (design 6.6)
     * @param manifestBytes size past which the next job starts a new manifest (ADR 0028)
     * @param compaction levels, compaction triggers and back-pressure thresholds (design 6.7, 6.11)
     * @param writeAheadLog false under Raft: no engine log; writes are durable once flushed (design 6.4)
     * @param bloomBitsPerKey bits of bloom filter per key in new SSTables, 10 by default (design 4.5, 6.5;
     *     tuned in ADR 0057); files already written keep theirs
     */
    public record Options(
            String directory,
            long logSegmentBytes,
            long memtableBytes,
            int blockBytes,
            long blockCacheBytes,
            int tableCacheFiles,
            long manifestBytes,
            CompactionOptions compaction,
            boolean writeAheadLog,
            int bloomBitsPerKey) {

        public Options {
            if (bloomBitsPerKey < 1 || bloomBitsPerKey > 40) {
                throw new IllegalArgumentException("bloom bits per key " + bloomBitsPerKey + " is outside 1 to 40");
            }
            if (directory.isEmpty() || directory.startsWith("/")) {
                throw new IllegalArgumentException("the engine directory is a sub-directory of the data directory");
            }
            if (memtableBytes < 1
                    || blockBytes < 1
                    || blockCacheBytes < 0
                    || tableCacheFiles < 1
                    || manifestBytes < 1) {
                throw new IllegalArgumentException("impossible engine options");
            }
        }

        /** Options with the default 10 bits of bloom filter per key (design 4.5). */
        public Options(
                String directory,
                long logSegmentBytes,
                long memtableBytes,
                int blockBytes,
                long blockCacheBytes,
                int tableCacheFiles,
                long manifestBytes,
                CompactionOptions compaction,
                boolean writeAheadLog) {
            this(
                    directory,
                    logSegmentBytes,
                    memtableBytes,
                    blockBytes,
                    blockCacheBytes,
                    tableCacheFiles,
                    manifestBytes,
                    compaction,
                    writeAheadLog,
                    BloomFilter.DEFAULT_BITS_PER_KEY);
        }

        /** The same options with {@code bits} of bloom filter per key in new files. */
        public Options withBloomBitsPerKey(int bits) {
            return new Options(
                    directory,
                    logSegmentBytes,
                    memtableBytes,
                    blockBytes,
                    blockCacheBytes,
                    tableCacheFiles,
                    manifestBytes,
                    compaction,
                    writeAheadLog,
                    bits);
        }

        /** Production defaults (design 6.3, 6.5, 6.6, 6.7; ADR 0028). */
        public static Options defaults() {
            return new Options(
                    "engine",
                    64L << 20,
                    16L << 20,
                    4 << 10,
                    64L << 20,
                    500,
                    4L << 20,
                    CompactionOptions.defaults(),
                    true);
        }

        /** The same options with the engine's own log switched off, as under Raft (design 6.4). */
        public Options withoutWriteAheadLog() {
            return new Options(
                    directory,
                    logSegmentBytes,
                    memtableBytes,
                    blockBytes,
                    blockCacheBytes,
                    tableCacheFiles,
                    manifestBytes,
                    compaction,
                    false,
                    bloomBitsPerKey);
        }
    }

    /**
     * Counters since open, for the simulator's report and the benchmarks' amplification figures (design
     * 15.3, 16.2).
     *
     * @param flushes flushes completed
     * @param compactions compactions completed, trivial moves included
     * @param trivialMoves compactions that moved a file down without rewriting it
     * @param userBytesWritten bytes of keys and values in the batches written
     * @param logBytesWritten bytes appended to the log: headers and record frames
     * @param flushBytesWritten bytes of SSTables written by flushes
     * @param compactionBytesRead bytes of SSTables read by compactions
     * @param compactionBytesWritten bytes of SSTables written by compactions
     * @param droppedVersions old versions compactions discarded
     * @param droppedTombstones tombstones compactions discarded
     * @param filesDeleted replaced SSTables deleted
     * @param pointReads point reads served
     * @param filesChecked SSTables whose range covered a point read's key, so that their filter (and maybe
     *     their data) was consulted
     * @param blockCacheHits data blocks found in the block cache, for reads and scans
     * @param blockCacheMisses data blocks read from disk, for reads and scans
     * @param filterNegatives files checked for a point read whose bloom filter ruled the key out; divided by
     *     {@code filesChecked}, the filter's useful rate (design 16.2)
     */
    public record Stats(
            long flushes,
            long compactions,
            long trivialMoves,
            long userBytesWritten,
            long logBytesWritten,
            long flushBytesWritten,
            long compactionBytesRead,
            long compactionBytesWritten,
            long droppedVersions,
            long droppedTombstones,
            long filesDeleted,
            long pointReads,
            long filesChecked,
            long blockCacheHits,
            long blockCacheMisses,
            long filterNegatives) {}

    private static final Listener NO_LISTENER = new Listener() {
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

    /** An open scan: what it sees, and the version whose files it reads. */
    private record OpenScan(long snapshot, Version version) {}

    /** What {@link #open} rebuilt, handed to the constructor. */
    private record Recovered(
            Optional<DurableLog> log,
            Memtable memtable,
            Version version,
            Manifest.Writer manifest,
            long lastSequence,
            List<String> notes) {}

    private final Storage storage;
    private final TaskRunner background;
    private final Options options;
    private final Storage.Lock lock;
    private final Optional<DurableLog> log; // empty under Raft (design 6.4)
    private final FlushJob flushJob;
    private final CompactionJob compactionJob;
    private final CompactionPicker picker;
    private final TableCache tables;
    private final List<String> openNotes;

    private Memtable active;
    private final ArrayDeque<Frozen> frozen = new ArrayDeque<>(); // newest first
    private Version version;
    private Manifest.Writer manifest; // handed to the running job; never used while one runs
    private long nextFileNumber; // only jobs take numbers, and one runs at a time
    private boolean jobRunning;
    private boolean compacting; // the running job is a compaction
    private boolean deleting;

    private final TreeMap<Long, OpenScan> scans = new TreeMap<>(); // by scan id
    private long nextScanId;
    private final TreeMap<Long, FileMeta> replaced = new TreeMap<>(); // compacted away, not yet deleted

    private final ArrayDeque<PendingWrite> notYetDurable = new ArrayDeque<>();
    private long lastSequence;
    private long durableSequence;
    private boolean failed;
    private boolean closed; // nothing starts after close(), not even from a callback still running
    private WriteStall stall = WriteStall.NONE;
    private Listener listener = NO_LISTENER;

    private long flushes;
    private long compactions;
    private long trivialMoves;
    private long userBytesWritten;
    private long flushBytesWritten;
    private long compactionBytesRead;
    private long compactionBytesWritten;
    private long droppedVersions;
    private long droppedTombstones;
    private long filesDeleted;
    private long pointReads;
    private long filesChecked;
    private long filterNegatives;

    private LsmEngine(
            Storage storage,
            TaskRunner background,
            Options options,
            PlantedBugs bugs,
            Storage.Lock lock,
            Recovered recovered) {
        this.storage = storage;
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
        this.flushJob =
                new FlushJob(storage, options.directory(), options.blockBytes(), options.bloomBitsPerKey(), bugs);
        this.compactionJob = new CompactionJob(
                storage,
                options.directory(),
                options.blockBytes(),
                options.bloomBitsPerKey(),
                options.compaction().targetFileBytes(),
                bugs);
        this.picker = new CompactionPicker(options.compaction());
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

            // 4. Replay the log from the recorded log number into a fresh memtable. Without a log (under Raft)
            // the engine holds exactly what was flushed.
            Memtable memtable = new TreeMemtable();
            long[] last = {version.flushedSequence()};
            Optional<DurableLog> log = Optional.empty();
            if (options.writeAheadLog()) {
                LogOptions logOptions = new LogOptions(
                        directory, FileNames.LOG_SUFFIX, options.logSegmentBytes(), WalRecords.MAX_PAYLOAD_BYTES);
                log = Optional.of(DurableLog.open(
                        storage, background, logOptions, bugs, version.logNumber(), record -> {
                            WalRecords.Decoded decoded = decode(record);
                            // Segments from the log number on hold only writes newer than the flushed sequence:
                            // the segment boundary was drawn when the flushed memtable was frozen.
                            if (decoded.sequence() <= last[0] || decoded.sequence() > InternalKey.MAX_SEQUENCE) {
                                throw new CorruptionException(
                                        "log sequence " + decoded.sequence() + " does not follow " + last[0]);
                            }
                            memtable.apply(decoded.batch(), decoded.sequence());
                            last[0] = decoded.sequence();
                        }));
            } else {
                for (String name : storage.list(directory)) {
                    if (name.endsWith(FileNames.LOG_SUFFIX)) {
                        // Writes in it would be lost silently: this engine ran standalone before.
                        throw new CorruptionException(directory + "/" + name + " exists, but the engine log is off");
                    }
                }
            }

            LsmEngine engine = new LsmEngine(
                    storage,
                    background,
                    options,
                    bugs,
                    lock,
                    new Recovered(log, memtable, version, manifest, last[0], notes));
            log.ifPresent(l -> l.setListener(engine.new LogListener()));
            engine.maybeStartJob(); // a level may already be over its limit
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

    /**
     * A consistent, frozen copy of the engine as of one sequence (design 10.3): a directory that is itself an
     * engine directory, holding a hard link to every SSTable of one version, and a manifest and CURRENT naming
     * exactly those. Compaction may delete the originals; the links keep the contents.
     *
     * @param directory where its files are, inside the data directory
     * @param sequence every write up to this sequence, and none after it, is in the copy; under Raft, a log index
     * @param files the names of its files in {@code directory}, in a fixed order: SSTables by number, then
     *     the manifest, then CURRENT
     */
    public record Checkpoint(String directory, long sequence, List<String> files) {
        public Checkpoint {
            files = List.copyOf(files);
        }
    }

    /**
     * Freezes the active memtable now, if it holds any write, so that a flush of everything written so far
     * starts (design 10.3, step 1). The listener hears when it is durable.
     */
    public void flush() {
        if (failed) {
            throw new IllegalStateException("the engine has stopped after a failure (design 7.7)");
        }
        long newestFrozen = frozen.isEmpty()
                ? version.flushedSequence()
                : frozen.peekFirst().lastSequence();
        if (lastSequence > newestFrozen) {
            freeze();
        }
    }

    /**
     * Takes a checkpoint of the flushed data in {@code directory}, which must not exist yet (design 10.3,
     * steps 2 to 4). The hard links are made now, on the event loop, while the version cannot change; the
     * manifest and CURRENT are written and flushed in the background, and {@code done} hears the outcome on
     * the event loop. Writes not yet flushed are not in it: call {@link #flush} first and wait for them
     * (ADR 0051).
     */
    public void checkpoint(String directory, Consumer<Outcome<Checkpoint>> done) {
        Version frozenVersion = version;
        List<String> files = new ArrayList<>();
        try {
            storage.createDirectory(directory);
            for (FileMeta file : frozenVersion.allFiles()) {
                storage.link(options.directory() + "/" + file.fileName(), directory + "/" + file.fileName());
            }
        } catch (IOException | RuntimeException e) {
            done.accept(new Outcome.Failure<>(e instanceof IOException io ? io : new IOException(e)));
            return;
        }
        List<FileMeta> tables = new ArrayList<>(frozenVersion.allFiles());
        tables.sort((a, b) -> Long.compare(a.number(), b.number()));
        for (FileMeta file : tables) {
            files.add(file.fileName());
        }
        long manifestNumber = frozenVersion.nextFileNumber();
        Version described = frozenVersion.withNextFileNumber(manifestNumber + 1);
        files.add(FileNames.manifest(manifestNumber));
        files.add(FileNames.CURRENT);
        background.submit(
                "checkpoint " + directory,
                () -> {
                    // Manifest.create flushes the directory too, which makes the links durable.
                    Manifest.create(storage, directory, manifestNumber, described)
                            .close();
                    return new Checkpoint(directory, described.flushedSequence(), files);
                },
                done);
    }

    /** Who to tell when writes become durable, when the engine fails, and when back-pressure changes. */
    public void setListener(Listener listener) {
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
        if (log.isPresent()) {
            long ticket = log.get().append(new LogRecord(WalRecords.WRITE_BATCH, WalRecords.encode(sequence, batch)));
            notYetDurable.addLast(new PendingWrite(ticket, sequence));
        }
        active.apply(batch, sequence);
        lastSequence = sequence;
        userBytesWritten += batch.userBytes();
        if (active.approximateBytes() >= options.memtableBytes()) {
            freeze();
        }
    }

    /** Makes the active memtable read-only, starts a new one, and schedules the flush (design 6.3). */
    private void freeze() {
        // every write in the frozen memtable is in older segments
        long logNumber = log.isPresent() ? log.get().startNewSegment() : version.logNumber();
        frozen.addFirst(new Frozen(active, lastSequence, logNumber));
        active = new TreeMemtable();
        maybeStartJob();
        reportStall();
    }

    /**
     * How far behind background work is (design 6.11): STOP at the level-0 stop threshold or with more than
     * two frozen memtables waiting, SLOWDOWN at the level-0 slowdown threshold, otherwise NONE.
     */
    public WriteStall writeStall() {
        int levelZero = version.files(0).size();
        CompactionOptions limits = options.compaction();
        if (levelZero >= limits.level0Stop() || frozen.size() > 2) {
            return WriteStall.STOP;
        }
        if (levelZero >= limits.level0Slowdown()) {
            return WriteStall.SLOWDOWN;
        }
        return WriteStall.NONE;
    }

    private void reportStall() {
        WriteStall now = writeStall();
        if (now != stall) {
            stall = now;
            listener.onWriteStall(now);
        }
    }

    /**
     * Starts the next background job, unless one is running: a flush if a memtable is waiting, otherwise a
     * compaction if a level is over its limit. Flushes go first because frozen memtables hold memory and
     * stop writes sooner than a full level 0 does (ADR 0034).
     */
    private void maybeStartJob() {
        if (jobRunning || failed || closed) {
            return;
        }
        if (!frozen.isEmpty()) {
            startFlush();
            return;
        }
        picker.pick(version).ifPresent(this::startCompaction);
    }

    private void startFlush() {
        Frozen oldest = frozen.peekLast();
        long fileNumber = nextFileNumber++;
        OptionalLong newManifest = takeManifestNumberIfDue();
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

    private void startCompaction(Compaction compaction) {
        OptionalLong newManifest = takeManifestNumberIfDue(); // before the outputs' numbers: see Input
        CompactionJob.Input input =
                new CompactionJob.Input(compaction, version, oldestSnapshot(), nextFileNumber, manifest, newManifest);
        jobRunning = true;
        compacting = true;
        background.submit(
                "compact level " + compaction.level() + " ("
                        + compaction.allInputs().size() + " files)",
                () -> compactionJob.run(input),
                outcome -> compactionDone(compaction, outcome));
    }

    /** A new manifest's number, if the active one has grown past its limit (ADR 0028). */
    private OptionalLong takeManifestNumberIfDue() {
        return manifest.size() >= options.manifestBytes() ? OptionalLong.of(nextFileNumber++) : OptionalLong.empty();
    }

    /** The oldest sequence any reader may still look at: the oldest open scan's, or the newest write. */
    private long oldestSnapshot() {
        long oldest = lastSequence;
        for (OpenScan scan : scans.values()) {
            oldest = Math.min(oldest, scan.snapshot());
        }
        return oldest;
    }

    private void flushDone(Frozen flushed, Outcome<FlushJob.Result> outcome) {
        jobRunning = false;
        switch (outcome) {
            case Outcome.Failure<FlushJob.Result> failure -> fail(failure.error());
            case Outcome.Success<FlushJob.Result> success -> {
                FlushJob.Result result = success.value();
                if (frozen.peekLast() != flushed) {
                    throw new IllegalStateException("flushes must complete oldest first");
                }
                version = result.version();
                manifest = result.manifest();
                nextFileNumber = version.nextFileNumber();
                frozen.removeLast();
                flushes++;
                flushBytesWritten += result.file().size();
                // Step 5 of the ordering rule: the SSTable is recorded, so the old segments may go.
                if (log.isPresent()) {
                    log.get().dropSegmentsBefore(version.logNumber());
                } else if (version.flushedSequence() > durableSequence) {
                    // Without a log, a write is durable once it is in an SSTable (design 6.4).
                    durableSequence = version.flushedSequence();
                    listener.onDurable(durableSequence);
                }
                maybeStartJob();
                reportStall();
            }
        }
    }

    private void compactionDone(Compaction compaction, Outcome<CompactionJob.Result> outcome) {
        jobRunning = false;
        compacting = false;
        switch (outcome) {
            case Outcome.Failure<CompactionJob.Result> failure -> fail(failure.error());
            case Outcome.Success<CompactionJob.Result> success -> {
                CompactionJob.Result result = success.value();
                version = result.version();
                manifest = result.manifest();
                nextFileNumber = version.nextFileNumber();
                picker.compacted(compaction);
                compactions++;
                compactionBytesRead += result.bytesRead();
                compactionBytesWritten += result.bytesWritten();
                droppedVersions += result.droppedVersions();
                droppedTombstones += result.droppedTombstones();
                if (compaction.isTrivialMove()) {
                    trivialMoves++;
                } else {
                    // Step 8: the inputs are no longer in the version; delete them once no scan reads them.
                    for (FileMeta file : compaction.allInputs()) {
                        replaced.put(file.number(), file);
                    }
                    deleteReplacedFiles();
                }
                maybeStartJob();
                reportStall();
            }
        }
    }

    /**
     * Most likely a failed fsync, which may have lost data the manifest relies on: stop for good (design
     * 7.7). Recovery decides what survived.
     */
    private void fail(Exception error) {
        failed = true;
        listener.onFailure(error);
    }

    /**
     * Deletes replaced files that no open scan's version names (ADR 0033). The files are already out of the
     * manifest, so a crash before or during this only leaves orphans, which the next open deletes.
     */
    private void deleteReplacedFiles() {
        if (deleting || closed || replaced.isEmpty()) {
            return;
        }
        List<FileMeta> unused = new ArrayList<>();
        for (FileMeta file : replaced.values()) {
            boolean pinned = scans.values().stream()
                    .anyMatch(scan -> scan.version().allFiles().contains(file));
            if (!pinned) {
                unused.add(file);
            }
        }
        if (unused.isEmpty()) {
            return;
        }
        for (FileMeta file : unused) {
            replaced.remove(file.number());
            try {
                tables.evict(file.number());
            } catch (IOException e) {
                // Closing a read handle cannot lose data; the delete below still goes ahead.
            }
        }
        deleting = true;
        String directory = options.directory();
        background.submit(
                "delete " + unused.size() + " replaced files",
                () -> {
                    for (FileMeta file : unused) {
                        storage.delete(directory + "/" + file.fileName());
                    }
                    return unused.size();
                },
                outcome -> {
                    deleting = false;
                    // A failed delete loses nothing: the file is an orphan, removed at the next open.
                    if (outcome instanceof Outcome.Success<Integer> success) {
                        filesDeleted += success.value();
                    }
                    deleteReplacedFiles();
                });
    }

    @Override
    public Optional<Bytes> get(Bytes key) throws IOException {
        pointReads++;
        return switch (lookup(key)) {
            case Lookup.Value value -> Optional.of(value.value());
            case Lookup.Tombstone _, Lookup.Missing _ -> Optional.empty();
        };
    }

    private void countFilterNegative(Lookup found) {
        if (found instanceof Lookup.Missing missing && missing.byFilter()) {
            filterNegatives++;
        }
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
                filesChecked++;
                found = tables.get(file).get(key);
                countFilterNegative(found);
                if (!(found instanceof Lookup.Missing)) {
                    return found;
                }
            }
        }
        for (int level = 1; level < Version.LEVELS; level++) {
            Optional<FileMeta> file = version.fileCovering(level, key);
            if (file.isPresent()) {
                filesChecked++;
                found = tables.get(file.get()).get(key);
                countFilterNegative(found);
                if (!(found instanceof Lookup.Missing)) {
                    return found;
                }
            }
        }
        return new Lookup.Missing();
    }

    /**
     * An ordered scan of the engine as it is now; later writes are invisible to it (ADR 0029). Until it is
     * closed, compaction keeps every version it may see and every file it reads (ADR 0033).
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
        long id = nextScanId++;
        scans.put(id, new OpenScan(lastSequence, version));
        return new SnapshotIterator(new MergingIterator(sources), lastSequence, () -> {
            scans.remove(id);
            deleteReplacedFiles();
        });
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

    /** What the log found and repaired at open; empty if the engine runs without its log. */
    public Optional<DurableLog.Recovery> recovery() {
        return log.map(DurableLog::recovery);
    }

    /** What else open did: orphans deleted, a torn manifest edit ignored. */
    public List<String> openNotes() {
        return openNotes;
    }

    /** Counters since open. */
    public Stats stats() {
        return new Stats(
                flushes,
                compactions,
                trivialMoves,
                userBytesWritten,
                log.map(DurableLog::bytesAppended).orElse(0L),
                flushBytesWritten,
                compactionBytesRead,
                compactionBytesWritten,
                droppedVersions,
                droppedTombstones,
                filesDeleted,
                pointReads,
                filesChecked,
                tables.blockCache().hits(),
                tables.blockCache().misses(),
                filterNegatives);
    }

    /** True while a log flush, a flush, a compaction or a file deletion runs in the background. */
    public boolean backgroundBusy() {
        return jobRunning || deleting || log.map(DurableLog::flushInFlight).orElse(false);
    }

    /** True while a memtable flush is the running job. */
    public boolean flushRunning() {
        return jobRunning && !compacting;
    }

    /** True while a compaction is the running job. */
    public boolean compactionRunning() {
        return compacting;
    }

    /** True if a flush or compaction is due, or files wait to be deleted. */
    public boolean backgroundWorkPending() {
        return !frozen.isEmpty()
                || picker.pick(version).isPresent()
                || replaced.values().stream()
                        .anyMatch(file -> scans.values().stream()
                                .noneMatch(scan -> scan.version().allFiles().contains(file)));
    }

    /** Bytes held by the active and the frozen memtables. */
    public long memtableBytes() {
        long bytes = active.approximateBytes();
        for (Frozen f : frozen) {
            bytes += f.memtable().approximateBytes();
        }
        return bytes;
    }

    /** Number of live SSTables in each level, from level 0 down. */
    public List<Integer> filesPerLevel() {
        List<Integer> counts = new ArrayList<>();
        for (int level = 0; level < Version.LEVELS; level++) {
            counts.add(version.files(level).size());
        }
        return counts;
    }

    /** Total bytes of live SSTables in each level, from level 0 down. */
    public List<Long> bytesPerLevel() {
        List<Long> bytes = new ArrayList<>();
        for (int level = 0; level < Version.LEVELS; level++) {
            bytes.add(version.levelBytes(level));
        }
        return bytes;
    }

    /** Number of live SSTables. */
    public int liveTables() {
        return version.allFiles().size();
    }

    /** Number of scans not yet closed. */
    public int openScans() {
        return scans.size();
    }

    /**
     * Closes the files. Writes not yet durable may be lost, exactly as in a crash. Only valid while no
     * background work is in flight. Replaced files still pinned by open scans stay on disk as orphans, which
     * the next open deletes.
     */
    @Override
    public void close() throws IOException {
        if (backgroundBusy()) {
            throw new IllegalStateException("close while background work is in flight");
        }
        // A caller may close the engine from inside one of its listener's calls, with the engine's own work
        // after that call still to run; once the directory is someone else's, that work must not touch it
        // (docs/bugs/0004).
        closed = true;
        if (log.isPresent()) {
            log.get().close();
        }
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
            fail(error);
        }
    }
}
