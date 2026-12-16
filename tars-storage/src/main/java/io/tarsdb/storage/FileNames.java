package io.tarsdb.storage;

import java.util.OptionalLong;

/**
 * Names of the engine's files (design 6.12).
 *
 * <pre>
 *   000012.sst        an SSTable
 *   000013.wal        an engine log segment (standalone mode); numbered by the log itself (ADR 0026)
 *   MANIFEST-000005   the manifest
 *   CURRENT           names the active manifest
 *   LOCK              keeps a second process out
 *   *.tmp             files being written; deleted at recovery
 * </pre>
 *
 * <p>SSTables and manifests share one counter, the manifest's "next file number", so no two ever share a
 * number, and a number is never reused (design 6.8).
 */
final class FileNames {

    static final String CURRENT = "CURRENT";
    static final String LOCK = "LOCK";
    static final String TABLE_SUFFIX = ".sst";
    static final String LOG_SUFFIX = ".wal";
    static final String TEMP_SUFFIX = ".tmp";
    static final String MANIFEST_PREFIX = "MANIFEST-";

    private FileNames() {}

    static String table(long number) {
        return padded(number) + TABLE_SUFFIX;
    }

    static String manifest(long number) {
        return MANIFEST_PREFIX + padded(number);
    }

    /** The number of an SSTable named {@code name}, if it is one. */
    static OptionalLong parseTable(String name) {
        if (!name.endsWith(TABLE_SUFFIX)) {
            return OptionalLong.empty();
        }
        return parseNumber(name.substring(0, name.length() - TABLE_SUFFIX.length()));
    }

    /** The number of an engine log segment named like {@code 000007.wal}, if it is one. */
    static OptionalLong parseLogSegment(String name) {
        return name.endsWith(LOG_SUFFIX)
                ? parseNumber(name.substring(0, name.length() - LOG_SUFFIX.length()))
                : OptionalLong.empty();
    }

    /** The number of a manifest named {@code name}, if it is one. */
    static OptionalLong parseManifest(String name) {
        if (!name.startsWith(MANIFEST_PREFIX)) {
            return OptionalLong.empty();
        }
        return parseNumber(name.substring(MANIFEST_PREFIX.length()));
    }

    /** Padded by hand: String.format uses the default locale, which may not print ASCII digits. */
    static String padded(long number) {
        String digits = Long.toString(number);
        return "0".repeat(Math.max(0, 6 - digits.length())) + digits;
    }

    private static OptionalLong parseNumber(String digits) {
        if (digits.length() < 6 || digits.length() > 18) {
            return OptionalLong.empty();
        }
        for (int i = 0; i < digits.length(); i++) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') {
                return OptionalLong.empty();
            }
        }
        long number = Long.parseLong(digits);
        // Only the canonical spelling counts, so one number has exactly one name.
        return padded(number).equals(digits) && number > 0 ? OptionalLong.of(number) : OptionalLong.empty();
    }
}
