package io.tarsdb.log;

import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.env.Storage;
import io.tarsdb.env.Storage.WritableFile;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * One file of records in the log's format, for small logs that live in a single file: the storage engine's
 * manifest (design 6.8, ADR 0028).
 *
 * <p>The manifest is a log of edits, so it gets the same protection as the Raft log for free: a header that
 * names the file, a length check and a chained checksum on every record, and the same torn-versus-corrupt
 * rules (design 7.8). It differs in one way: it is never continued after a restart. The engine reads it once
 * at startup, then writes a fresh manifest and switches {@code CURRENT} to it. So a torn final record is
 * simply ignored, never cut off, and there is no segment rolling.
 */
public final class RecordFile {

    private RecordFile() {}

    /**
     * What {@link #read} found.
     *
     * @param records every valid record, oldest first
     * @param tornTail why the end of the file was ignored, if a crash tore its final record
     */
    public record Contents(List<LogRecord> records, Optional<String> tornTail) {
        public Contents {
            records = List.copyOf(records);
        }
    }

    /**
     * Reads every record of a file written by {@link #create}.
     *
     * @param fileId the number the file was created with; the header must carry it
     * @throws CorruptionException if flushed data is damaged
     */
    public static Contents read(Storage storage, String path, long fileId, int maxPayloadBytes) throws IOException {
        byte[] data;
        try (Storage.ReadableFile file = storage.openRead(path)) {
            long size = file.size();
            if (size > Integer.MAX_VALUE - 8) {
                throw new CorruptionException(path + " is too large: " + size + " bytes");
            }
            data = new byte[(int) size];
            int position = 0;
            while (position < data.length) {
                int read = file.read(position, data, position, data.length - position);
                if (read <= 0) {
                    throw new IOException(path + ": unexpected end of file at byte " + position);
                }
                position += read;
            }
        }
        // The file was fully flushed, header included, before anything pointed at it, so a bad header is
        // damage, never a crash.
        String badHeader = LogFormat.validateHeader(data, fileId);
        if (!badHeader.isEmpty()) {
            throw new CorruptionException(path + ": " + badHeader);
        }
        List<LogRecord> records = new ArrayList<>();
        SegmentScanner.Outcome outcome = SegmentScanner.scan(data, true, maxPayloadBytes, records::add);
        return switch (outcome) {
            case SegmentScanner.Outcome.Clean _ -> new Contents(records, Optional.empty());
            case SegmentScanner.Outcome.TornTail torn ->
                new Contents(records, Optional.of(path + " at byte " + torn.validEnd() + ": " + torn.reason()));
            case SegmentScanner.Outcome.Corrupt corrupt ->
                throw new CorruptionException(path + " at byte " + corrupt.position() + ": " + corrupt.reason());
        };
    }

    /**
     * Creates a new file and writes its header. Nothing is durable until {@link Writer#sync}, and the file's
     * name only after the caller syncs its directory.
     */
    public static Writer create(Storage storage, String path, long fileId) throws IOException {
        WritableFile file = storage.create(path);
        byte[] header = LogFormat.header(fileId);
        try {
            file.write(header);
        } catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
        return new Writer(file, LogFormat.chainSeed(header), header.length);
    }

    /** Appends records to a file made by {@link #create}. Used by one thread at a time. */
    public static final class Writer implements AutoCloseable {

        private final WritableFile file;
        private final ByteWriter buffer = new ByteWriter();
        private int chain;
        private long size;
        private boolean everSynced;

        private Writer(WritableFile file, int chain, long size) {
            this.file = file;
            this.chain = chain;
            this.size = size;
        }

        /** Appends a record. Not durable until {@link #sync}. */
        public void append(LogRecord record) throws IOException {
            buffer.reset();
            chain = LogFormat.writeFrame(buffer, chain, record.type(), record.payload());
            file.write(buffer.toByteArray());
            size += buffer.size();
        }

        /** Makes everything appended so far durable. A failure is fatal (design 7.7). */
        public void sync() throws IOException {
            // The first sync of a new file also flushes its metadata, as for a new log segment (design 7.6).
            file.sync(!everSynced);
            everSynced = true;
        }

        /** Bytes in the file, including any not yet synced. */
        public long size() {
            return size;
        }

        /** Closes the file without syncing it. */
        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}
