package io.tarsdb.storage;

/**
 * When to compact, how big the levels and files may grow, and when to hold writes back (design 6.7, 6.11).
 *
 * @param level0Trigger level 0 is compacted once it holds this many files
 * @param level0Slowdown at this many level-0 files the engine asks for writes to be delayed slightly
 * @param level0Stop at this many level-0 files the engine asks for writes to pause
 * @param level1Bytes target total size of level 1; each deeper level's target is {@code levelMultiplier}
 *     times the one above
 * @param levelMultiplier growth factor between levels
 * @param targetFileBytes compaction output files are cut at about this size
 */
public record CompactionOptions(
        int level0Trigger,
        int level0Slowdown,
        int level0Stop,
        long level1Bytes,
        int levelMultiplier,
        long targetFileBytes) {

    public CompactionOptions {
        if (level0Trigger < 1
                || level0Slowdown < level0Trigger
                || level0Stop < level0Slowdown
                || level1Bytes < 1
                || levelMultiplier < 2
                || targetFileBytes < 1) {
            throw new IllegalArgumentException("impossible compaction options");
        }
    }

    /** The design's defaults: 4, 8 and 12 files; 64 MiB level 1; 10x per level; 8 MiB files. */
    public static CompactionOptions defaults() {
        return new CompactionOptions(4, 8, 12, 64L << 20, 10, 8L << 20);
    }

    /** Target total size of {@code level} (1 or deeper). */
    long targetBytes(int level) {
        if (level < 1) {
            throw new IllegalArgumentException("level 0 is limited by file count, not size");
        }
        long target = level1Bytes;
        for (int i = 1; i < level; i++) {
            target = target > Long.MAX_VALUE / levelMultiplier ? Long.MAX_VALUE : target * levelMultiplier;
        }
        return target;
    }
}
