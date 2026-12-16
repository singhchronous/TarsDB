package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalLong;

/**
 * The set of live SSTables and the level of each, plus the counters that go with them (design 6.8).
 *
 * <p>A version never changes. A flush or compaction makes a new one by applying a {@link VersionEdit};
 * readers holding the old one are unaffected. The manifest is the log of those edits, so replaying it
 * rebuilds the current version after a restart.
 *
 * <p><b>Order within a level.</b> Level 0 holds whole flushed memtables, whose key ranges overlap; a newer
 * file must be consulted first, so level 0 is kept newest first (higher file number first). Deeper levels
 * (from milestone 3) hold files with disjoint ranges, kept in key order for binary search.
 *
 * @param logNumber standalone mode: engine log segments below this are obsolete
 * @param nextFileNumber the next file number to hand out
 * @param flushedSequence every write up to here is in SSTables (design 6.1, {@code flushedSequence()})
 */
record Version(List<List<FileMeta>> levels, long logNumber, long nextFileNumber, long flushedSequence) {

    /** Number of levels (design 6.7). */
    static final int LEVELS = 7;

    private static final Comparator<FileMeta> NEWEST_FIRST =
            Comparator.comparingLong(FileMeta::number).reversed();
    private static final Comparator<FileMeta> BY_SMALLEST_KEY = Comparator.comparing(FileMeta::smallest);

    Version {
        if (levels.size() != LEVELS) {
            throw new IllegalArgumentException("a version has " + LEVELS + " levels, not " + levels.size());
        }
        List<List<FileMeta>> copy = new ArrayList<>();
        for (List<FileMeta> level : levels) {
            copy.add(List.copyOf(level));
        }
        levels = List.copyOf(copy);
    }

    /** The version of a brand-new engine: no files, log segments from 1, file numbers from 1. */
    static Version empty() {
        List<List<FileMeta>> levels = new ArrayList<>();
        for (int i = 0; i < LEVELS; i++) {
            levels.add(List.of());
        }
        return new Version(levels, 1, 1, 0);
    }

    /** The files of one level, in that level's order. */
    List<FileMeta> files(int level) {
        return levels.get(level);
    }

    /** Every live file, level by level. */
    List<FileMeta> allFiles() {
        List<FileMeta> all = new ArrayList<>();
        levels.forEach(all::addAll);
        return all;
    }

    /** This version with the next file number moved to {@code next}. */
    Version withNextFileNumber(long next) {
        return new Version(levels, logNumber, next, flushedSequence);
    }

    /**
     * The version after {@code edit}.
     *
     * @throws IllegalArgumentException if the edit deletes a file that is not here, adds one that already
     *     is, or moves a counter backwards; replaying a manifest turns this into corruption
     */
    Version apply(VersionEdit edit) {
        List<List<FileMeta>> next = new ArrayList<>();
        for (List<FileMeta> level : levels) {
            next.add(new ArrayList<>(level));
        }
        for (VersionEdit.DeletedFile deleted : edit.deleted()) {
            boolean removed = next.get(deleted.level()).removeIf(f -> f.number() == deleted.number());
            if (!removed) {
                throw new IllegalArgumentException("file " + deleted.number() + " is not in level " + deleted.level());
            }
        }
        List<FileMeta> present = new ArrayList<>();
        next.forEach(present::addAll);
        for (VersionEdit.AddedFile added : edit.added()) {
            long number = added.file().number();
            if (present.stream().anyMatch(f -> f.number() == number)) {
                throw new IllegalArgumentException("file " + number + " is already live");
            }
            next.get(added.level()).add(added.file());
            present.add(added.file());
        }
        next.get(0).sort(NEWEST_FIRST);
        for (int level = 1; level < LEVELS; level++) {
            next.get(level).sort(BY_SMALLEST_KEY);
        }
        long log = forward("log number", logNumber, edit.logNumber());
        long nextFile = forward("next file number", nextFileNumber, edit.nextFileNumber());
        long flushed = forward("flushed sequence", flushedSequence, edit.flushedSequence());
        for (FileMeta file : present) {
            if (file.number() >= nextFile) {
                throw new IllegalArgumentException(
                        "file " + file.number() + " is not below the next file number " + nextFile);
            }
        }
        return new Version(next, log, nextFile, flushed);
    }

    /** An edit that builds this whole version from {@link #empty}: the first record of a new manifest. */
    VersionEdit snapshot() {
        List<VersionEdit.AddedFile> added = new ArrayList<>();
        for (int level = 0; level < LEVELS; level++) {
            for (FileMeta file : levels.get(level)) {
                added.add(new VersionEdit.AddedFile(level, file));
            }
        }
        return new VersionEdit(
                OptionalLong.of(logNumber),
                OptionalLong.of(nextFileNumber),
                OptionalLong.of(flushedSequence),
                List.of(),
                added);
    }

    /** True if {@code userKey} lies within the file's key range. */
    static boolean covers(FileMeta file, Bytes userKey) {
        return file.smallest().userKey().compareTo(userKey) <= 0
                && userKey.compareTo(file.largest().userKey()) <= 0;
    }

    private static long forward(String what, long current, OptionalLong proposed) {
        if (proposed.isEmpty()) {
            return current;
        }
        if (proposed.getAsLong() < current) {
            throw new IllegalArgumentException(
                    what + " moves backwards from " + current + " to " + proposed.getAsLong());
        }
        return proposed.getAsLong();
    }
}
