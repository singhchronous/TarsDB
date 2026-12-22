package io.tarsdb.log;

import java.util.Objects;
import java.util.OptionalLong;

/**
 * Where a log lives and how big its pieces may be.
 *
 * @param directory the directory holding the segment files, such as {@code "engine"}; created if missing
 * @param fileSuffix the segment file extension, such as {@code ".wal"} (design 6.12)
 * @param segmentBytes a new segment starts once the current one would grow past this. 64 MiB in production
 *     (design 11.6); the simulator uses a few hundred bytes so segments roll constantly.
 * @param maxPayloadBytes the largest payload {@link DurableLog#append} accepts. A length field claiming more
 *     than this was never written by us, so replay treats it as corruption.
 * @param preallocateBytes how far ahead of its records the current segment is filled with zeros, so that
 *     records are written over bytes the file already has and a flush need not make a new file length durable
 *     (ADR 0060). 0 turns this off: every flush then grows the file.
 * @param groupCommit true (the design): a flush takes every record waiting. False: one record per flush, so
 *     the benchmarks can show what batching is worth (design 15.4; ADR 0061). Never off in production.
 */
public record LogOptions(
        String directory,
        String fileSuffix,
        long segmentBytes,
        int maxPayloadBytes,
        int preallocateBytes,
        boolean groupCommit) {

    /** Production defaults (design 11.6): 64 MiB segments, records up to 4 MiB, no preallocation. */
    public static LogOptions defaults(String directory, String fileSuffix) {
        return new LogOptions(directory, fileSuffix, 64L << 20, 4 << 20);
    }

    /** Options without preallocation. */
    public LogOptions(String directory, String fileSuffix, long segmentBytes, int maxPayloadBytes) {
        this(directory, fileSuffix, segmentBytes, maxPayloadBytes, 0, true);
    }

    /** The same options with another preallocation distance (ADR 0060). */
    public LogOptions withPreallocateBytes(int bytes) {
        return new LogOptions(directory, fileSuffix, segmentBytes, maxPayloadBytes, bytes, groupCommit);
    }

    /** The same options with group commit on or off (ADR 0061). */
    public LogOptions withGroupCommit(boolean on) {
        return new LogOptions(directory, fileSuffix, segmentBytes, maxPayloadBytes, preallocateBytes, on);
    }

    public LogOptions {
        Objects.requireNonNull(directory, "directory");
        Objects.requireNonNull(fileSuffix, "fileSuffix");
        if (directory.isEmpty() || directory.startsWith("/") || directory.endsWith("/")) {
            throw new IllegalArgumentException("directory must be a relative path: '" + directory + "'");
        }
        if (!fileSuffix.startsWith(".")) {
            throw new IllegalArgumentException("fileSuffix must start with '.': " + fileSuffix);
        }
        if (segmentBytes <= LogFormat.HEADER_BYTES) {
            throw new IllegalArgumentException("segmentBytes too small: " + segmentBytes);
        }
        if (maxPayloadBytes < 1) {
            throw new IllegalArgumentException("maxPayloadBytes must be positive: " + maxPayloadBytes);
        }
        if (preallocateBytes < 0) {
            throw new IllegalArgumentException("preallocateBytes must not be negative: " + preallocateBytes);
        }
    }

    /** Segment files are named by a six-digit, zero-padded id: {@code 000001.wal} (design 6.12, ADR 0022). */
    String fileName(long segmentId) {
        // Padded by hand: String.format would use the default locale, which may not print ASCII digits.
        String digits = Long.toString(segmentId);
        return "0".repeat(Math.max(0, 6 - digits.length())) + digits + fileSuffix;
    }

    String path(long segmentId) {
        return directory + "/" + fileName(segmentId);
    }

    /** The segment id in {@code fileName}, or empty if it is not one of this log's segment files. */
    public OptionalLong parseSegmentId(String fileName) {
        if (!fileName.endsWith(fileSuffix)) {
            return OptionalLong.empty();
        }
        String stem = fileName.substring(0, fileName.length() - fileSuffix.length());
        if (stem.length() < 6 || stem.length() > 18) {
            return OptionalLong.empty();
        }
        for (int i = 0; i < stem.length(); i++) {
            char c = stem.charAt(i);
            if (c < '0' || c > '9') {
                return OptionalLong.empty();
            }
        }
        long id = Long.parseLong(stem);
        return fileName(id).equals(fileName) && id >= 1 ? OptionalLong.of(id) : OptionalLong.empty();
    }

    /** The directory that contains {@link #directory}: {@code ""} for a top-level one. */
    String parentDirectory() {
        int slash = directory.lastIndexOf('/');
        return slash < 0 ? "" : directory.substring(0, slash);
    }
}
