package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.PlantedBug;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.env.Storage;
import io.tarsdb.env.Storage.WritableFile;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * Runs one compaction: merges its inputs into new files one level down and records the swap in the manifest
 * (design 6.7, steps 1 to 7). Deleting the inputs (step 8) is the event loop's job, once this reports success
 * and no open scan still reads them (ADR 0033).
 *
 * <p>Runs as a background task, under the same rules as {@link FlushJob}: its inputs are immutable files
 * and an immutable version, it writes only new files, and it is the only job touching the manifest while it
 * runs. It opens its own handles on the input files, with no block cache, because the engine's caches belong
 * to the event loop.
 *
 * <p><b>What survives the merge</b> (steps 3 and 4). The merged stream gives each user key's versions newest
 * first. A version is dropped when a newer version of the same key is visible to every reader: to every open
 * scan and to every future read. In numbers, when the newer version's sequence is at or below the
 * <em>oldest snapshot</em> (the oldest open scan's, or the last sequence if none is open). A tombstone at or
 * below the oldest snapshot is itself dropped only if no level deeper than the output could hold the key;
 * otherwise an older value down there would come back to life.
 *
 * <p><b>Output files</b> are cut at about the target size, but only between two user keys, never between two
 * versions of one key: a deeper level is searched for the one file covering a key, so a key's versions must
 * all be in that file.
 *
 * <p>Planted bugs (design 13.5): B10 drops a tombstone without looking at deeper levels; B11 skips the
 * directory sync; B12 records the outputs in the manifest before syncing them.
 */
final class CompactionJob {

    /**
     * Everything the job needs, captured on the event loop.
     *
     * @param compaction what to merge
     * @param base the version the compaction was picked from
     * @param oldestSnapshot versions hidden by a newer one at or below this are invisible to every reader
     * @param firstFileNumber the first number for an output file; the job takes consecutive numbers from it.
     *     A new manifest's number, if any, is below it, so the edit's next file number covers both
     * @param manifest the active manifest
     * @param newManifest if present, start a new manifest with this number instead of appending
     */
    record Input(
            Compaction compaction,
            Version base,
            long oldestSnapshot,
            long firstFileNumber,
            Manifest.Writer manifest,
            OptionalLong newManifest) {}

    /**
     * What the job produced.
     *
     * @param version the new version: inputs gone, outputs added
     * @param manifest the active manifest afterwards
     * @param outputs the new files, in key order
     * @param bytesRead bytes of input files read
     * @param bytesWritten bytes of output files written
     * @param droppedVersions entries left out because a newer version hides them from everyone
     * @param droppedTombstones tombstones left out because nothing below could hold their key
     */
    record Result(
            Version version,
            Manifest.Writer manifest,
            List<FileMeta> outputs,
            long bytesRead,
            long bytesWritten,
            long droppedVersions,
            long droppedTombstones) {}

    private final Storage storage;
    private final String directory;
    private final int blockBytes;
    private final int bloomBitsPerKey;
    private final long targetFileBytes;
    private final PlantedBugs bugs;

    CompactionJob(
            Storage storage,
            String directory,
            int blockBytes,
            int bloomBitsPerKey,
            long targetFileBytes,
            PlantedBugs bugs) {
        this.storage = storage;
        this.directory = directory;
        this.blockBytes = blockBytes;
        this.bloomBitsPerKey = bloomBitsPerKey;
        this.targetFileBytes = targetFileBytes;
        this.bugs = bugs;
    }

    Result run(Input input) throws IOException {
        Compaction compaction = input.compaction();
        if (compaction.isTrivialMove()) {
            return trivialMove(input);
        }
        List<FileMeta> outputs = new ArrayList<>();
        List<WritableFile> open = new ArrayList<>();
        long nextNumber = input.firstFileNumber();
        long droppedVersions = 0;
        long droppedTombstones = 0;
        boolean b12 = bugs.isOn(PlantedBug.B12);
        try (TableCache inputs = new TableCache(
                storage, directory, new BlockCache(0), compaction.allInputs().size())) {
            List<InternalIterator> sources = new ArrayList<>();
            for (FileMeta file : compaction.allInputs()) {
                sources.add(new TableIterator(inputs, file));
            }
            MergingIterator merged = new MergingIterator(sources);

            // Steps 2 to 5: merge, keep what someone can still see, cut files at the target size.
            TableBuilder builder = null;
            Bytes currentKey = null; // the user key whose versions are passing by
            long newerSequence = Long.MAX_VALUE; // sequence of the previous version of currentKey
            for (merged.seekToFirst(); merged.isValid(); merged.next()) {
                InternalKey key = merged.key();
                boolean sameKey = key.userKey().equals(currentKey);
                if (!sameKey) {
                    currentKey = key.userKey();
                    newerSequence = Long.MAX_VALUE;
                }
                boolean hiddenFromEveryone = newerSequence <= input.oldestSnapshot();
                newerSequence = key.sequence();
                if (hiddenFromEveryone) {
                    droppedVersions++;
                    continue;
                }
                if (key.type() == ValueType.DELETE
                        && key.sequence() <= input.oldestSnapshot()
                        && (bugs.isOn(PlantedBug.B10)
                                || !deeperLevelMayHold(input.base(), compaction.outputLevel(), key.userKey()))) {
                    // No reader can see anything older, and nothing older exists below: the tombstone has
                    // nothing left to hide. Its older versions here follow it out (newerSequence is set).
                    droppedTombstones++;
                    continue;
                }
                if (builder != null && !sameKey && builder.estimatedFileBytes() >= targetFileBytes) {
                    outputs.add(finishOutput(builder, nextNumber++, open.getLast(), b12));
                    builder = null;
                }
                if (builder == null) {
                    WritableFile file = storage.create(directory + "/" + FileNames.table(nextNumber));
                    open.add(file);
                    builder = new TableBuilder(file, blockBytes, bloomBitsPerKey);
                }
                builder.add(key, merged.value());
            }
            if (builder != null) {
                outputs.add(finishOutput(builder, nextNumber++, open.getLast(), b12));
            }
            if (!b12 && !outputs.isEmpty() && !bugs.isOn(PlantedBug.B11)) {
                storage.syncDirectory(directory); // step 6: the outputs' names; B11 forgets it
            }

            // Step 7: one edit swaps the inputs for the outputs.
            List<VersionEdit.DeletedFile> deleted = new ArrayList<>();
            for (FileMeta file : compaction.inputs()) {
                deleted.add(new VersionEdit.DeletedFile(compaction.level(), file.number()));
            }
            for (FileMeta file : compaction.nextInputs()) {
                deleted.add(new VersionEdit.DeletedFile(compaction.outputLevel(), file.number()));
            }
            List<VersionEdit.AddedFile> added = new ArrayList<>();
            for (FileMeta file : outputs) {
                added.add(new VersionEdit.AddedFile(compaction.outputLevel(), file));
            }
            VersionEdit edit = new VersionEdit(
                    OptionalLong.empty(), OptionalLong.of(nextNumber), OptionalLong.empty(), deleted, added);
            Version version = input.base().apply(edit);
            Manifest.Writer manifest =
                    Manifest.commit(storage, directory, input.manifest(), input.newManifest(), edit, version);

            if (b12) {
                // B12: the manifest already names the outputs; only now are they made durable.
                for (WritableFile file : open) {
                    file.sync(true);
                }
                storage.syncDirectory(directory);
            }
            long written = 0;
            for (FileMeta file : outputs) {
                written += file.size();
            }
            return new Result(
                    version, manifest, outputs, compaction.inputBytes(), written, droppedVersions, droppedTombstones);
        } finally {
            for (WritableFile file : open) {
                file.close();
            }
        }
    }

    /** Finishes an output file and, unless B12 is on, syncs it (step 6). */
    private static FileMeta finishOutput(TableBuilder builder, long number, WritableFile file, boolean b12)
            throws IOException {
        FileMeta meta = builder.finish(number);
        if (!b12) {
            file.sync(true);
        }
        return meta;
    }

    /** The file moves one level down by a manifest edit alone; its bytes are not touched. */
    private Result trivialMove(Input input) throws IOException {
        Compaction compaction = input.compaction();
        FileMeta file = compaction.inputs().getFirst();
        VersionEdit edit = new VersionEdit(
                OptionalLong.empty(),
                // A new manifest's number was taken before firstFileNumber: record that it is used.
                OptionalLong.of(input.firstFileNumber()),
                OptionalLong.empty(),
                List.of(new VersionEdit.DeletedFile(compaction.level(), file.number())),
                List.of(new VersionEdit.AddedFile(compaction.outputLevel(), file)));
        Version version = input.base().apply(edit);
        Manifest.Writer manifest =
                Manifest.commit(storage, directory, input.manifest(), input.newManifest(), edit, version);
        return new Result(version, manifest, List.of(file), 0, 0, 0, 0);
    }

    /** design 6.7 step 4: could any level below the output hold a version of {@code userKey}? */
    static boolean deeperLevelMayHold(Version version, int outputLevel, Bytes userKey) {
        for (int level = outputLevel + 1; level < Version.LEVELS; level++) {
            if (version.fileCovering(level, userKey).isPresent()) {
                return true;
            }
        }
        return false;
    }
}
