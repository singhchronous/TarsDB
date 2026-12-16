package io.tarsdb.storage;

import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Storage;
import io.tarsdb.env.Storage.WritableFile;
import java.io.IOException;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Writes one frozen memtable to a new level-0 SSTable and records it in the manifest (design 6.3, 6.9).
 *
 * <p>Runs as a background task. Everything it needs is handed to it when it starts and is either immutable
 * (the frozen memtable, the current version) or touched by no one else while it runs (the new file, and the
 * manifest, because the engine runs one background job at a time). It returns its result for the event loop
 * to install.
 *
 * <p><b>The ordering rule</b> (design 6.9), step by step:
 *
 * <ol>
 *   <li>write the new SSTable completely;
 *   <li>flush the file;
 *   <li>flush its directory, so the file's name is durable;
 *   <li>append the edit naming the file to the manifest, and flush the manifest;
 *   <li>only now may anything that depended on the old state go: here, the old log segments, which the
 *       event loop drops once this job reports success.
 * </ol>
 *
 * <p>A crash before step 4 leaves an orphan file that nothing names; recovery deletes it, and the log still
 * holds every write in it. A crash after step 4 leaves the flush complete. There is no moment at which the
 * manifest names a file that might be missing or incomplete.
 *
 * <p>Planted bugs (design 13.5, planted in milestone 2 by ADR 0031): B11 skips step 3; B12 does step 4 before steps 2 and 3.
 */
final class FlushJob {

    /**
     * Everything the job needs, captured on the event loop.
     *
     * @param memtable the frozen memtable; never written again
     * @param fileNumber the new SSTable's number
     * @param logNumber log segments below this hold only writes that are in this or older SSTables
     * @param flushedSequence the last sequence number in the memtable
     * @param nextFileNumber the next file number once this job's numbers are taken
     * @param base the version this job's edit applies to
     * @param manifest the active manifest
     * @param newManifest if present, start a new manifest with this number instead of appending
     */
    record Input(
            Memtable memtable,
            long fileNumber,
            long logNumber,
            long flushedSequence,
            long nextFileNumber,
            Version base,
            Manifest.Writer manifest,
            OptionalLong newManifest) {}

    /**
     * What the job produced.
     *
     * @param version the new version, with the file added
     * @param file the new SSTable
     * @param manifest the active manifest afterwards: the same one, or a new one
     */
    record Result(Version version, FileMeta file, Manifest.Writer manifest) {}

    private final Storage storage;
    private final String directory;
    private final int blockBytes;
    private final PlantedBugs bugs;

    FlushJob(Storage storage, String directory, int blockBytes, PlantedBugs bugs) {
        this.storage = storage;
        this.directory = directory;
        this.blockBytes = blockBytes;
        this.bugs = bugs;
    }

    Result run(Input input) throws IOException {
        String path = directory + "/" + FileNames.table(input.fileNumber());
        WritableFile file = storage.create(path);
        try {
            // Step 1: write the whole file.
            TableBuilder builder = new TableBuilder(file, blockBytes);
            Optional<Entry> entry = input.memtable().first();
            while (entry.isPresent()) {
                builder.add(entry.get().key(), entry.get().value());
                entry = input.memtable().higher(entry.get().key());
            }
            FileMeta meta = builder.finish(input.fileNumber());

            boolean b12 = bugs.isOn(PlantedBug.B12);
            if (!b12) {
                file.sync(true); // step 2
                if (!bugs.isOn(PlantedBug.B11)) {
                    storage.syncDirectory(directory); // step 3; B11 forgets it
                }
            }

            // Step 4: record the file in the manifest.
            VersionEdit edit = new VersionEdit(
                    OptionalLong.of(input.logNumber()),
                    OptionalLong.of(input.nextFileNumber()),
                    OptionalLong.of(input.flushedSequence()),
                    List.of(),
                    List.of(new VersionEdit.AddedFile(0, meta)));
            Version version = input.base().apply(edit);
            Manifest.Writer manifest = input.manifest();
            if (input.newManifest().isPresent()) {
                manifest =
                        Manifest.create(storage, directory, input.newManifest().getAsLong(), version);
                Manifest.Writer old = input.manifest();
                old.close();
                storage.delete(directory + "/" + FileNames.manifest(old.number()));
                storage.syncDirectory(directory);
            } else {
                manifest.append(edit);
            }

            if (b12) {
                // B12: the manifest already names the file, and only now is the file made durable. A crash
                // just before this leaves the manifest pointing at a file that is torn or missing.
                file.sync(true);
                storage.syncDirectory(directory);
            }
            return new Result(version, meta, manifest);
        } finally {
            file.close();
        }
    }
}
