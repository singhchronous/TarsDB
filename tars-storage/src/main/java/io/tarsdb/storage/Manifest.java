package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.env.Storage;
import io.tarsdb.log.LogRecord;
import io.tarsdb.log.RecordFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The manifest: the log of {@link VersionEdit}s that says which SSTables are live, and the {@code CURRENT}
 * file that says which manifest to read (design 6.8, ADR 0028).
 *
 * <p><b>Format.</b> A manifest is a {@link RecordFile}: the log's header, length check and chained
 * checksums, one record per edit. The first record describes the whole version; each later one is a
 * change. {@code CURRENT} holds the manifest's name and a newline.
 *
 * <p><b>Switching manifests.</b> A new manifest is written completely and flushed, its directory entry is
 * flushed, and only then does {@code CURRENT} change: through a temporary file that is flushed and renamed
 * over {@code CURRENT}, followed by a directory flush. Rename is atomic, so after any crash {@code CURRENT}
 * names a complete manifest, old or new.
 *
 * <p>The engine starts a new manifest at every open (so an old one is never appended to after a crash
 * may have torn its end), and when the current one passes a size limit.
 */
final class Manifest {

    /** Record type of a version edit inside the manifest. */
    static final int EDIT_RECORD = 1;

    /** Largest edit accepted on reading; a snapshot of many files is still far below it. */
    static final int MAX_EDIT_BYTES = 64 << 20;

    private static final String CURRENT_TEMP = FileNames.CURRENT + FileNames.TEMP_SUFFIX;

    private Manifest() {}

    /**
     * What reading the manifest found.
     *
     * @param version the live files and counters
     * @param manifestNumber the number of the manifest that was read
     * @param tornTail why a final edit was ignored, if a crash tore it before it was flushed
     */
    record Recovered(Version version, long manifestNumber, Optional<String> tornTail) {}

    /**
     * Reads {@code CURRENT} and replays the manifest it names.
     *
     * @return empty if there is no {@code CURRENT}: the engine has never completed its first open
     * @throws CorruptionException if {@code CURRENT} or the manifest is damaged
     */
    static Optional<Recovered> recover(Storage storage, String directory) throws IOException {
        String currentPath = directory + "/" + FileNames.CURRENT;
        if (!storage.exists(currentPath)) {
            return Optional.empty();
        }
        long number = readCurrent(storage, currentPath);
        String path = directory + "/" + FileNames.manifest(number);
        if (!storage.exists(path)) {
            throw new CorruptionException(currentPath + " names " + FileNames.manifest(number) + ", which is missing");
        }
        RecordFile.Contents contents = RecordFile.read(storage, path, number, MAX_EDIT_BYTES);
        if (contents.records().isEmpty()) {
            // The snapshot edit was flushed before CURRENT named this file, so it cannot be missing.
            throw new CorruptionException(path + " holds no edits");
        }
        Version version = Version.empty();
        for (LogRecord record : contents.records()) {
            if (record.type() != EDIT_RECORD) {
                throw new CorruptionException(path + ": unknown record type " + record.type());
            }
            try {
                version = version.apply(VersionEdit.decode(record.payload().toByteArray()));
            } catch (DecodeException | IllegalArgumentException e) {
                // The record passed its checksum, so this is what was written: a bug, or damage that
                // happened to keep the checksum. Either way the version cannot be trusted.
                throw new CorruptionException(path + ": bad version edit: " + e.getMessage(), e);
            }
        }
        return Optional.of(new Recovered(version, number, contents.tornTail()));
    }

    /**
     * Writes a new manifest numbered {@code number} holding {@code version}, and points {@code CURRENT} at
     * it. Every step is flushed before the next, so a crash at any point leaves {@code CURRENT} naming a
     * complete manifest. Deleting the previous manifest is the caller's job, after this returns.
     */
    static Writer create(Storage storage, String directory, long number, Version version) throws IOException {
        RecordFile.Writer file = RecordFile.create(storage, directory + "/" + FileNames.manifest(number), number);
        try {
            file.append(
                    new LogRecord(EDIT_RECORD, Bytes.ofOwned(version.snapshot().encode())));
            file.sync();
            storage.syncDirectory(directory); // the manifest's name is durable before CURRENT names it

            String temp = directory + "/" + CURRENT_TEMP;
            try (Storage.WritableFile current = storage.create(temp)) {
                current.write((FileNames.manifest(number) + "\n").getBytes(StandardCharsets.US_ASCII));
                current.sync(true);
            }
            storage.rename(temp, directory + "/" + FileNames.CURRENT);
            storage.syncDirectory(directory);
        } catch (IOException | RuntimeException e) {
            file.close();
            throw e;
        }
        return new Writer(file, number);
    }

    /**
     * Records {@code edit} (which turns the current version into {@code after}): step 4 of the ordering rule
     * (design 6.9). Appends it to {@code current}, or, if {@code newManifest} is given, writes a new manifest
     * holding all of {@code after}, switches {@code CURRENT} to it and deletes the old one (ADR 0028).
     *
     * @return the active manifest afterwards
     */
    static Writer commit(
            Storage storage,
            String directory,
            Writer current,
            OptionalLong newManifest,
            VersionEdit edit,
            Version after)
            throws IOException {
        if (newManifest.isEmpty()) {
            current.append(edit);
            return current;
        }
        Writer next = create(storage, directory, newManifest.getAsLong(), after);
        current.close();
        storage.delete(directory + "/" + FileNames.manifest(current.number()));
        storage.syncDirectory(directory);
        return next;
    }

    /** The manifest number named by the {@code CURRENT} file at {@code path}. */
    private static long readCurrent(Storage storage, String path) throws IOException {
        byte[] data;
        try (Storage.ReadableFile file = storage.openRead(path)) {
            long size = file.size();
            if (size > 64) {
                throw new CorruptionException(path + " is " + size + " bytes; it should hold one file name");
            }
            data = new byte[(int) size];
            int read = data.length == 0 ? 0 : file.read(0, data, 0, data.length);
            if (read != data.length) {
                throw new IOException(path + ": short read");
            }
        }
        String text = new String(data, StandardCharsets.US_ASCII);
        OptionalLong number = text.endsWith("\n")
                ? FileNames.parseManifest(text.substring(0, text.length() - 1))
                : OptionalLong.empty();
        if (number.isEmpty()) {
            // Written through a flushed temporary file and an atomic rename, so never half-written.
            throw new CorruptionException(path + " does not name a manifest");
        }
        return number.getAsLong();
    }

    /** Appends edits to the active manifest. Used by one background job at a time. */
    static final class Writer implements AutoCloseable {

        private final RecordFile.Writer file;
        private final long number;

        private Writer(RecordFile.Writer file, long number) {
            this.file = file;
            this.number = number;
        }

        /** Appends an edit and flushes it: step 4 of the ordering rule (design 6.9). */
        void append(VersionEdit edit) throws IOException {
            file.append(new LogRecord(EDIT_RECORD, Bytes.ofOwned(edit.encode())));
            file.sync();
        }

        long number() {
            return number;
        }

        long size() {
            return file.size();
        }

        @Override
        public void close() throws IOException {
            file.close();
        }
    }
}
