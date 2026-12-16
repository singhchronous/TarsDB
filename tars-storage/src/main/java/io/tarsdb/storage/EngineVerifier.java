package io.tarsdb.storage;

import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.env.Storage;
import io.tarsdb.log.LogFormat;
import io.tarsdb.log.LogRecord;
import io.tarsdb.log.RecordFile;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Checks every checksum in an engine directory without changing anything: the {@code tars verify} tool (ADR 0035)
 * (design 11.7, 16.6).
 *
 * <p>It reads what recovery would read and more: the manifest, every SSTable (live or orphan) from footer to
 * last data block, and every log segment. Where recovery would repair something (cut a torn log tail, delete
 * an orphan) it only reports it. Damage is a <em>problem</em>; anything recovery handles on its own is a
 * <em>note</em>. A node whose directory has problems is treated as lost (design 16.6).
 */
public final class EngineVerifier {

    /**
     * What the check found.
     *
     * @param checked one line per file checked, with what was in it
     * @param notes things recovery would handle on its own: orphans, a torn tail at the end of the log
     * @param problems damage: a node must not start on this directory
     */
    public record Report(List<String> checked, List<String> notes, List<String> problems) {

        public Report {
            checked = List.copyOf(checked);
            notes = List.copyOf(notes);
            problems = List.copyOf(problems);
        }

        /** True if nothing is damaged. */
        public boolean ok() {
            return problems.isEmpty();
        }
    }

    private final Storage storage;
    private final String directory;
    private final List<String> checked = new ArrayList<>();
    private final List<String> notes = new ArrayList<>();
    private final List<String> problems = new ArrayList<>();

    private EngineVerifier(Storage storage, String directory) {
        this.storage = storage;
        this.directory = directory;
    }

    /** Checks the engine directory {@code directory}, such as {@code "engine"}. */
    public static Report verify(Storage storage, String directory) throws IOException {
        EngineVerifier verifier = new EngineVerifier(storage, directory);
        verifier.run();
        return new Report(verifier.checked, verifier.notes, verifier.problems);
    }

    private void run() throws IOException {
        if (!storage.exists(directory)) {
            problems.add(directory + " does not exist");
            return;
        }
        Optional<Version> version = checkManifest();
        List<String> names = storage.list(directory);
        List<Long> segments = new ArrayList<>();
        for (String name : names) {
            OptionalLong table = FileNames.parseTable(name);
            OptionalLong segment = FileNames.parseLogSegment(name);
            if (table.isPresent()) {
                checkTable(name, table.getAsLong(), version);
            } else if (segment.isPresent()) {
                segments.add(segment.getAsLong());
            } else if (name.endsWith(FileNames.TEMP_SUFFIX)) {
                notes.add(name + ": temporary file; the next open deletes it");
            }
        }
        if (version.isPresent()) {
            for (FileMeta file : version.get().allFiles()) {
                if (!names.contains(file.fileName())) {
                    problems.add(file.fileName() + ": live SSTable is missing");
                }
            }
        }
        for (int i = 0; i < segments.size(); i++) {
            checkSegment(segments.get(i), i == segments.size() - 1, version);
        }
    }

    /** Replays the manifest CURRENT names; reports other manifests as left over. */
    private Optional<Version> checkManifest() throws IOException {
        Optional<Manifest.Recovered> recovered;
        try {
            recovered = Manifest.recover(storage, directory);
        } catch (CorruptionException e) {
            problems.add("manifest: " + e.getMessage());
            return Optional.empty();
        }
        if (recovered.isEmpty()) {
            for (String name : storage.list(directory)) {
                if (FileNames.parseTable(name).isPresent()
                        || FileNames.parseLogSegment(name).isPresent()) {
                    problems.add(FileNames.CURRENT + " is missing, but data files exist");
                    break;
                }
            }
            notes.add("no " + FileNames.CURRENT + ": an engine that has never been opened");
            return Optional.empty();
        }
        Manifest.Recovered manifest = recovered.get();
        Version version = manifest.version();
        checked.add(FileNames.manifest(manifest.manifestNumber()) + ": "
                + version.allFiles().size()
                + " live SSTables, log number " + version.logNumber() + ", flushed sequence "
                + version.flushedSequence());
        manifest.tornTail().ifPresent(torn -> notes.add("manifest: torn last edit, ignored at open: " + torn));
        for (String name : storage.list(directory)) {
            OptionalLong number = FileNames.parseManifest(name);
            if (number.isPresent() && number.getAsLong() != manifest.manifestNumber()) {
                notes.add(name + ": not named by CURRENT; the next open deletes it");
            }
        }
        return Optional.of(version);
    }

    /** Opens the table, reads every entry, and checks it against its properties and the manifest. */
    private void checkTable(String name, long number, Optional<Version> version) throws IOException {
        Optional<FileMeta> live = version.flatMap(
                v -> v.allFiles().stream().filter(f -> f.number() == number).findFirst());
        String path = directory + "/" + name;
        try (TableCache cache = new TableCache(storage, directory, new BlockCache(0), 1)) {
            FileMeta meta;
            if (live.isPresent()) {
                meta = live.get();
            } else {
                try (Table table = Table.inspect(storage, path, number, new BlockCache(0))) {
                    meta = table.meta();
                }
                notes.add(name + ": orphan, not in the manifest; the next open deletes it");
            }
            TableProperties properties = cache.get(meta).properties();
            long entries = 0;
            long tombstones = 0;
            InternalKey previous = null;
            TableIterator it = new TableIterator(cache, meta);
            for (it.seekToFirst(); it.isValid(); it.next()) {
                InternalKey key = it.key();
                if (previous != null && previous.compareTo(key) >= 0) {
                    throw new CorruptionException(path + ": entries out of order at " + key);
                }
                previous = key;
                entries++;
                if (key.type() == ValueType.DELETE) {
                    tombstones++;
                }
            }
            if (entries != properties.entries() || tombstones != properties.tombstones()) {
                throw new CorruptionException(path + " holds " + entries + " entries (" + tombstones
                        + " tombstones); its properties say " + properties.entries() + " ("
                        + properties.tombstones() + ")");
            }
            checked.add(name + ": " + entries + " entries, " + tombstones + " tombstones, " + meta.size() + " bytes"
                    + (live.isPresent() ? "" : " (orphan)"));
        } catch (CorruptionException e) {
            problems.add(name + ": " + e.getMessage());
        }
    }

    /**
     * Reads every record of a log segment and decodes each write batch. A torn tail is normal at the end of
     * the last segment (the next open cuts it off) and damage anywhere else (design 7.8).
     */
    private void checkSegment(long number, boolean last, Optional<Version> version) throws IOException {
        String name = FileNames.padded(number) + FileNames.LOG_SUFFIX;
        if (version.isPresent() && number < version.get().logNumber()) {
            notes.add(name + ": already flushed to SSTables; the next open deletes it unread");
            return;
        }
        String path = directory + "/" + name;
        if (last && storage.size(path) < LogFormat.HEADER_BYTES) {
            notes.add(name + ": created by a crash before its header was written; the next open deletes it");
            return;
        }
        try {
            RecordFile.Contents contents = RecordFile.read(storage, path, number, WalRecords.MAX_PAYLOAD_BYTES);
            for (LogRecord record : contents.records()) {
                if (record.type() != WalRecords.WRITE_BATCH) {
                    throw new CorruptionException("unknown record type " + record.type());
                }
                try {
                    WalRecords.decode(record.payload());
                } catch (DecodeException | IllegalArgumentException e) {
                    throw new CorruptionException("unreadable write batch: " + e.getMessage(), e);
                }
            }
            if (contents.tornTail().isPresent()) {
                if (last) {
                    notes.add(name + ": torn tail, cut off at the next open: "
                            + contents.tornTail().get());
                } else {
                    problems.add(name + ": torn record in a segment that is not the last: "
                            + contents.tornTail().get());
                }
            }
            checked.add(name + ": " + contents.records().size() + " write batches");
        } catch (CorruptionException e) {
            problems.add(name + ": " + e.getMessage());
        }
    }
}
