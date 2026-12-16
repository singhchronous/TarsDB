package io.tarsdb.storage;

import io.tarsdb.common.Bytes;
import java.util.ArrayList;
import java.util.List;

/**
 * One chosen compaction: files from {@code level} merged with the overlapping files of the level below
 * (design 6.7).
 *
 * @param level the level being compacted, 0 to 5
 * @param inputs the chosen files of {@code level}
 * @param nextInputs the files of {@code level + 1} whose ranges overlap the inputs
 */
record Compaction(int level, List<FileMeta> inputs, List<FileMeta> nextInputs) {

    Compaction {
        if (level < 0 || level >= Version.LEVELS - 1) {
            throw new IllegalArgumentException("level " + level + " has no level below it");
        }
        if (inputs.isEmpty()) {
            throw new IllegalArgumentException("a compaction needs at least one input");
        }
        inputs = List.copyOf(inputs);
        nextInputs = List.copyOf(nextInputs);
    }

    /** Where the output goes. */
    int outputLevel() {
        return level + 1;
    }

    /**
     * A single file with nothing below it to merge with is moved down by a manifest edit, without being
     * rewritten (design 6.7, "a trivial move").
     */
    boolean isTrivialMove() {
        return inputs.size() == 1 && nextInputs.isEmpty();
    }

    /** Every input, both levels. */
    List<FileMeta> allInputs() {
        List<FileMeta> all = new ArrayList<>(inputs);
        all.addAll(nextInputs);
        return all;
    }

    /** The smallest user key among the inputs of {@code level}. */
    Bytes smallestUserKey() {
        Bytes smallest = inputs.getFirst().smallest().userKey();
        for (FileMeta file : inputs) {
            if (file.smallest().userKey().compareTo(smallest) < 0) {
                smallest = file.smallest().userKey();
            }
        }
        return smallest;
    }

    /** The largest user key among the inputs of {@code level}. */
    Bytes largestUserKey() {
        Bytes largest = inputs.getFirst().largest().userKey();
        for (FileMeta file : inputs) {
            if (file.largest().userKey().compareTo(largest) > 0) {
                largest = file.largest().userKey();
            }
        }
        return largest;
    }

    /** Total bytes of every input file. */
    long inputBytes() {
        long total = 0;
        for (FileMeta file : allInputs()) {
            total += file.size();
        }
        return total;
    }
}
