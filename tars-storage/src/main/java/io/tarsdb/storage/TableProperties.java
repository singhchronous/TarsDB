package io.tarsdb.storage;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;

/**
 * Facts about one SSTable, stored in its properties block (design 6.5, ADR 0030).
 *
 * <p>The reader cross-checks them against the manifest when it opens the file: a file whose smallest or
 * largest key differs from what the manifest recorded is not the file the manifest meant, and is treated as
 * corruption. Milestone 3's tools ({@code tars dump}, {@code tars verify}) print them.
 *
 * @param entries number of entries, every version of every key
 * @param tombstones how many of them are deletes
 * @param smallest the first internal key in the file
 * @param largest the last internal key in the file
 * @param smallestSequence the lowest sequence number in the file
 * @param largestSequence the highest sequence number in the file
 * @param rawKeyBytes total bytes of the encoded internal keys before prefix compression
 * @param rawValueBytes total bytes of the values
 */
record TableProperties(
        long entries,
        long tombstones,
        InternalKey smallest,
        InternalKey largest,
        long smallestSequence,
        long largestSequence,
        long rawKeyBytes,
        long rawValueBytes) {

    /** Encoded as varints and length-prefixed encoded keys, in the order of the fields. */
    byte[] encode() {
        return new ByteWriter()
                .writeVarLong(entries)
                .writeVarLong(tombstones)
                .writeLengthPrefixed(Bytes.ofOwned(smallest.encode()))
                .writeLengthPrefixed(Bytes.ofOwned(largest.encode()))
                .writeVarLong(smallestSequence)
                .writeVarLong(largestSequence)
                .writeVarLong(rawKeyBytes)
                .writeVarLong(rawValueBytes)
                .toByteArray();
    }

    /** @throws DecodeException if the bytes are not a properties block */
    static TableProperties decode(byte[] block) {
        ByteReader reader = new ByteReader(block);
        TableProperties properties = new TableProperties(
                reader.readVarLong(),
                reader.readVarLong(),
                InternalKey.decode(reader.readLengthPrefixed().toByteArray()),
                InternalKey.decode(reader.readLengthPrefixed().toByteArray()),
                reader.readVarLong(),
                reader.readVarLong(),
                reader.readVarLong(),
                reader.readVarLong());
        if (!reader.isAtEnd()) {
            throw new DecodeException("trailing bytes after the table properties");
        }
        return properties;
    }
}
