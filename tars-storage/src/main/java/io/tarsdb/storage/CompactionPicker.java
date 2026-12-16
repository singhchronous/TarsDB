package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Decides which compaction, if any, to run next (design 6.7, "Choosing a compaction").
 *
 * <p><b>Scores.</b> Each level gets a score: file count divided by the trigger for level 0, total bytes
 * divided by the target size for deeper levels. The level with the highest score at or above 1 is compacted;
 * a tie goes to the shallower level. The last level has nothing below it and is never compacted.
 *
 * <p><b>Which files.</b> In level 0 the ranges overlap, so the picker takes the oldest file and then every
 * level-0 file whose range overlaps the ones taken so far, until the set stops growing. Leaving an older
 * overlapping file behind would be wrong: its stale value would stay in level 0, which reads search before
 * level 1, and so would hide the newer value just moved down. In deeper levels the picker takes one file, in
 * rotating key order: the first file after where the last compaction of that level ended, wrapping round at
 * the end, so every key range gets its turn.
 *
 * <p>The rotation point lives only in memory. After a restart each level starts again from its smallest key
 * (ADR 0032).
 *
 * <p>Used only on the event loop.
 */
final class CompactionPicker {

    private final CompactionOptions options;
    private final List<Optional<Bytes>> pointers = new ArrayList<>(); // per level: last compacted key

    CompactionPicker(CompactionOptions options) {
        this.options = options;
        for (int level = 0; level < Version.LEVELS; level++) {
            pointers.add(Optional.empty());
        }
    }

    /** How urgently {@code level} needs compacting; 1 or more means it should be compacted. */
    double score(Version version, int level) {
        if (level == 0) {
            return (double) version.files(0).size() / options.level0Trigger();
        }
        return (double) version.levelBytes(level) / options.targetBytes(level);
    }

    /** The compaction to run next, or empty if every level is within its limit. */
    Optional<Compaction> pick(Version version) {
        int chosen = -1;
        double best = 0;
        for (int level = 0; level < Version.LEVELS - 1; level++) {
            double score = score(version, level);
            if (score >= 1 && score > best) { // strictly greater: a tie keeps the shallower level
                chosen = level;
                best = score;
            }
        }
        if (chosen < 0) {
            return Optional.empty();
        }
        List<FileMeta> inputs = chosen == 0 ? levelZeroInputs(version) : List.of(nextInRotation(version, chosen));
        Compaction draft = new Compaction(chosen, inputs, List.of());
        List<FileMeta> next = version.overlapping(chosen + 1, draft.smallestUserKey(), draft.largestUserKey());
        return Optional.of(new Compaction(chosen, inputs, next));
    }

    /** Remembers where a compaction of its level ended, so the next one of that level starts after it. */
    void compacted(Compaction compaction) {
        pointers.set(compaction.level(), Optional.of(compaction.largestUserKey()));
    }

    /** The oldest level-0 file plus every level-0 file overlapping the growing set. */
    private static List<FileMeta> levelZeroInputs(Version version) {
        List<FileMeta> files = version.files(0); // newest first
        List<FileMeta> taken = new ArrayList<>();
        taken.add(files.getLast());
        Bytes smallest = files.getLast().smallest().userKey();
        Bytes largest = files.getLast().largest().userKey();
        boolean grew = true;
        while (grew) {
            grew = false;
            for (FileMeta file : files) {
                if (!taken.contains(file)
                        && file.largest().userKey().compareTo(smallest) >= 0
                        && file.smallest().userKey().compareTo(largest) <= 0) {
                    taken.add(file);
                    if (file.smallest().userKey().compareTo(smallest) < 0) {
                        smallest = file.smallest().userKey();
                    }
                    if (file.largest().userKey().compareTo(largest) > 0) {
                        largest = file.largest().userKey();
                    }
                    grew = true;
                }
            }
        }
        return taken;
    }

    /** The first file of {@code level} after the level's rotation point, or its first file. */
    private FileMeta nextInRotation(Version version, int level) {
        List<FileMeta> files = version.files(level); // in key order
        Optional<Bytes> pointer = pointers.get(level);
        if (pointer.isPresent()) {
            for (FileMeta file : files) {
                if (file.smallest().userKey().compareTo(pointer.get()) > 0) {
                    return file;
                }
            }
        }
        return files.getFirst();
    }
}
