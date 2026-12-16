package io.tarsdb.storage;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * One change to the set of live files, as recorded in the manifest (design 6.8).
 *
 * <p>Every field is optional: a flush adds one file and moves the flushed sequence and log number forward;
 * a compaction (milestone 3) deletes some files and adds others; the first edit of a new manifest sets
 * everything at once, describing the whole version.
 *
 * <p><b>Encoding.</b> A list of fields, each a tag byte followed by its value. Varints for numbers,
 * length-prefixed encoded internal keys for keys (ADR 0028):
 *
 * <pre>
 *   1  log number          varint
 *   2  next file number    varint
 *   3  flushed sequence    varint
 *   4  deleted file        level varint, file number varint
 *   5  added file          level varint, file number varint, size varint, smallest key, largest key
 * </pre>
 *
 * <p>An unknown tag is an error, not something to skip: a newer format this code does not understand must
 * not be half-read.
 *
 * @param logNumber standalone mode: engine log segments below this are obsolete
 * @param nextFileNumber the next number to give a new file, so numbers are never reused
 * @param flushedSequence every write up to here is in SSTables
 * @param deleted files removed from the version
 * @param added files added to the version
 */
record VersionEdit(
        OptionalLong logNumber,
        OptionalLong nextFileNumber,
        OptionalLong flushedSequence,
        List<DeletedFile> deleted,
        List<AddedFile> added) {

    static final int TAG_LOG_NUMBER = 1;
    static final int TAG_NEXT_FILE_NUMBER = 2;
    static final int TAG_FLUSHED_SEQUENCE = 3;
    static final int TAG_DELETED_FILE = 4;
    static final int TAG_ADDED_FILE = 5;

    /** A file leaving level {@code level}. */
    record DeletedFile(int level, long number) {}

    /** A file joining level {@code level}. */
    record AddedFile(int level, FileMeta file) {}

    VersionEdit {
        deleted = List.copyOf(deleted);
        added = List.copyOf(added);
    }

    byte[] encode() {
        ByteWriter out = new ByteWriter();
        logNumber.ifPresent(n -> out.writeByte(TAG_LOG_NUMBER).writeVarLong(n));
        nextFileNumber.ifPresent(n -> out.writeByte(TAG_NEXT_FILE_NUMBER).writeVarLong(n));
        flushedSequence.ifPresent(n -> out.writeByte(TAG_FLUSHED_SEQUENCE).writeVarLong(n));
        for (DeletedFile file : deleted) {
            out.writeByte(TAG_DELETED_FILE).writeVarInt(file.level()).writeVarLong(file.number());
        }
        for (AddedFile add : added) {
            FileMeta file = add.file();
            out.writeByte(TAG_ADDED_FILE)
                    .writeVarInt(add.level())
                    .writeVarLong(file.number())
                    .writeVarLong(file.size())
                    .writeLengthPrefixed(Bytes.ofOwned(file.smallest().encode()))
                    .writeLengthPrefixed(Bytes.ofOwned(file.largest().encode()));
        }
        return out.toByteArray();
    }

    /** @throws DecodeException if the bytes are not an edit this code understands */
    static VersionEdit decode(byte[] bytes) {
        ByteReader in = new ByteReader(bytes);
        OptionalLong logNumber = OptionalLong.empty();
        OptionalLong nextFileNumber = OptionalLong.empty();
        OptionalLong flushedSequence = OptionalLong.empty();
        List<DeletedFile> deleted = new ArrayList<>();
        List<AddedFile> added = new ArrayList<>();
        while (!in.isAtEnd()) {
            int tag = in.readByte();
            switch (tag) {
                case TAG_LOG_NUMBER -> logNumber = OptionalLong.of(in.readVarLong());
                case TAG_NEXT_FILE_NUMBER -> nextFileNumber = OptionalLong.of(in.readVarLong());
                case TAG_FLUSHED_SEQUENCE -> flushedSequence = OptionalLong.of(in.readVarLong());
                case TAG_DELETED_FILE -> deleted.add(new DeletedFile(level(in), in.readVarLong()));
                case TAG_ADDED_FILE -> {
                    int level = level(in);
                    long number = in.readVarLong();
                    long size = in.readVarLong();
                    InternalKey smallest =
                            InternalKey.decode(in.readLengthPrefixed().toByteArray());
                    InternalKey largest =
                            InternalKey.decode(in.readLengthPrefixed().toByteArray());
                    try {
                        added.add(new AddedFile(level, new FileMeta(number, size, smallest, largest)));
                    } catch (IllegalArgumentException e) {
                        throw new DecodeException(e.getMessage());
                    }
                }
                default -> throw new DecodeException("unknown version edit tag " + tag);
            }
        }
        return new VersionEdit(logNumber, nextFileNumber, flushedSequence, deleted, added);
    }

    private static int level(ByteReader in) {
        int level = in.readVarInt();
        if (level >= Version.LEVELS) {
            throw new DecodeException("level " + level + " does not exist");
        }
        return level;
    }
}
