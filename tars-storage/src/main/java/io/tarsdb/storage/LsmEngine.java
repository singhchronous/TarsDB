package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Storage;
import io.tarsdb.env.TaskRunner;
import io.tarsdb.log.DurableLog;
import io.tarsdb.log.LogOptions;
import io.tarsdb.log.LogRecord;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Optional;

/**
 * The storage engine in standalone mode: its own write-ahead log in front of a memtable (design 6.3, 6.4).
 *
 * <p><b>A write</b> is first appended to the log, then applied to the memtable, so a read sees it at once.
 * It is <em>durable</em> only when the log's group commit has flushed it; the {@link DurabilityListener}
 * reports that, and only then may anyone be told the write is saved (design 4.1).
 *
 * <p><b>Opening</b> replays the log into a fresh memtable. The log has already cut off any torn tail, so
 * what is replayed is exactly a prefix of the writes made before the crash: every flushed one, plus perhaps
 * some that were written but not yet flushed.
 *
 * <p>Milestone 1 keeps everything in the memtable. Flushing it to SSTables, and with that, deleting old log
 * segments, comes in milestone 2. Under Raft (milestone 5) the engine's log is switched off, because the Raft
 * log already holds every command (design 6.4).
 */
public final class LsmEngine implements KvEngine {

    /** Told when writes become durable, or when the engine must stop. Called on the event loop. */
    public interface DurabilityListener {

        /** Every write with a sequence up to and including {@code sequence} is durable. */
        void onDurable(long sequence);

        /** The log failed to flush; the engine refuses further writes and the node must stop (design 7.7). */
        void onFailure(Exception error);
    }

    /**
     * Engine settings.
     *
     * @param directory the engine's directory inside the data directory (design 11.3)
     * @param logSegmentBytes size at which the log starts a new segment
     */
    public record Options(String directory, long logSegmentBytes) {

        /** Production defaults: {@code engine}, with 64 MiB log segments. */
        public static Options defaults() {
            return new Options("engine", 64L << 20);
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

    private final Storage.Lock lock;
    private final DurableLog log;
    private final Memtable memtable;
    private final ArrayDeque<PendingWrite> notYetDurable = new ArrayDeque<>();
    private long lastSequence;
    private long durableSequence;
    private boolean failed;
    private DurabilityListener listener = NO_LISTENER;

    private LsmEngine(Storage.Lock lock, DurableLog log, Memtable memtable, long lastSequence) {
        this.lock = lock;
        this.log = log;
        this.memtable = memtable;
        this.lastSequence = lastSequence;
        this.durableSequence = lastSequence; // what recovery found is on disk
    }

    /**
     * Opens the engine, recovering every write that survived the last crash.
     *
     * @throws CorruptionException if flushed data is damaged; the node must refuse to start
     */
    public static LsmEngine open(Storage storage, TaskRunner background, Options options, PlantedBugs bugs)
            throws IOException {
        if (!storage.exists(options.directory())) {
            storage.createDirectory(options.directory());
            storage.syncDirectory("");
        }
        Storage.Lock lock = storage.lock(options.directory() + "/LOCK");

        Memtable memtable = new TreeMemtable();
        long[] last = {0};
        LogOptions logOptions = new LogOptions(
                options.directory(), ".wal", options.logSegmentBytes(), WriteBatch.MAX_VALUE_BYTES + (64 << 10));
        DurableLog log;
        try {
            log = DurableLog.open(storage, background, logOptions, bugs, record -> {
                WalRecords.Decoded decoded = decode(record);
                if (decoded.sequence() <= last[0] || decoded.sequence() > InternalKey.MAX_SEQUENCE) {
                    throw new CorruptionException("log sequence " + decoded.sequence() + " does not follow " + last[0]);
                }
                memtable.apply(decoded.batch(), decoded.sequence());
                last[0] = decoded.sequence();
            });
        } catch (IOException | RuntimeException e) {
            lock.close(); // refusing to start: let go of the directory
            throw e;
        }

        LsmEngine engine = new LsmEngine(lock, log, memtable, last[0]);
        log.setListener(engine.new LogListener());
        return engine;
    }

    /** Who to tell when writes become durable. */
    public void setDurabilityListener(DurabilityListener listener) {
        this.listener = listener;
    }

    @Override
    public void write(WriteBatch batch, long sequence) {
        if (failed) {
            throw new IllegalStateException("the engine has stopped after a log failure (design 7.7)");
        }
        if (sequence <= lastSequence || sequence > InternalKey.MAX_SEQUENCE) {
            throw new IllegalArgumentException("sequence " + sequence + " must follow " + lastSequence);
        }
        // Write-ahead: the log first, then the memtable (design 4.3).
        long ticket = log.append(new LogRecord(WalRecords.WRITE_BATCH, WalRecords.encode(sequence, batch)));
        memtable.apply(batch, sequence);
        lastSequence = sequence;
        notYetDurable.addLast(new PendingWrite(ticket, sequence));
    }

    @Override
    public Optional<Bytes> get(Bytes key) {
        return switch (memtable.get(key)) {
            case Lookup.Value value -> Optional.of(value.value());
            case Lookup.Tombstone _, Lookup.Missing _ -> Optional.empty();
        };
    }

    @Override
    public long lastSequence() {
        return lastSequence;
    }

    /** Every write up to this sequence is durable. */
    public long durableSequence() {
        return durableSequence;
    }

    /** What the log found and repaired at open. */
    public DurableLog.Recovery recovery() {
        return log.recovery();
    }

    /** Closes the files. Writes not yet durable may be lost, exactly as in a crash. */
    @Override
    public void close() throws IOException {
        log.close();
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
