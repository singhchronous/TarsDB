package io.tarsdb.storage;

import java.util.Objects;

/**
 * What the manifest records about one SSTable (design 6.8).
 *
 * @param number the file number; the file is named {@code number.sst}, zero-padded to 6 digits
 * @param size the file's size in bytes; recovery checks it (design 6.10)
 * @param smallest the first internal key in the file
 * @param largest the last internal key in the file
 */
record FileMeta(long number, long size, InternalKey smallest, InternalKey largest) {

    FileMeta {
        Objects.requireNonNull(smallest, "smallest");
        Objects.requireNonNull(largest, "largest");
        if (number < 1 || size < 0) {
            throw new IllegalArgumentException("impossible file " + number + " of " + size + " bytes");
        }
    }

    /** The file's name inside the engine directory. */
    String fileName() {
        return FileNames.table(number);
    }
}
