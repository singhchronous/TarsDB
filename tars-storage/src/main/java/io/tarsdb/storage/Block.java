package io.tarsdb.storage;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;

/**
 * Reads a block written by {@link BlockBuilder} (design 6.5).
 *
 * <p>A block is immutable once read, so one decoded block can sit in the block cache and serve any number
 * of readers. Each reader gets its own {@link Cursor}, which holds the position.
 *
 * <p>The block's checksum has already passed when this class sees the bytes, so they are exactly what was
 * written. Every length is still checked against the block's size: a format bug must show up as an error,
 * never as a read past the end or a wrong answer.
 */
final class Block {

    private final byte[] contents;
    private final int restartsStart; // where the restart offsets begin; entries end here
    private final int restartCount;

    private Block(byte[] contents, int restartsStart, int restartCount) {
        this.contents = contents;
        this.restartsStart = restartsStart;
        this.restartCount = restartCount;
    }

    /**
     * Checks the restart array and wraps the block.
     *
     * @throws DecodeException if the layout is impossible
     */
    static Block decode(byte[] contents) {
        if (contents.length < 8) {
            throw new DecodeException("block of " + contents.length + " bytes is too short");
        }
        int count = new ByteReader(contents, contents.length - 4, 4).readFixed32();
        if (count < 1 || count > (contents.length - 4) / 4) {
            throw new DecodeException("block claims " + Integer.toUnsignedString(count) + " restart points");
        }
        int restartsStart = contents.length - 4 - count * 4;
        ByteReader restarts = new ByteReader(contents, restartsStart, count * 4);
        int previous = -1;
        for (int i = 0; i < count; i++) {
            int offset = restarts.readFixed32();
            if (offset <= previous || offset >= restartsStart || (i == 0 && offset != 0)) {
                throw new DecodeException("restart point " + i + " at impossible offset " + offset);
            }
            previous = offset;
        }
        return new Block(contents, restartsStart, count);
    }

    /** Bytes the block occupies in memory; what the block cache counts. */
    int sizeInBytes() {
        return contents.length;
    }

    /** A new cursor, not yet positioned. Call {@link Cursor#seekToFirst} or {@link Cursor#seek} first. */
    Cursor cursor() {
        return new Cursor();
    }

    private int restartOffset(int index) {
        return new ByteReader(contents, restartsStart + index * 4, 4).readFixed32();
    }

    /** A position inside the block. Not shared between readers. */
    final class Cursor {

        private int next = restartsStart; // offset of the entry after the current one
        private byte[] key = new byte[0];
        private int valueOffset;
        private int valueLength;
        private boolean valid;

        boolean isValid() {
            return valid;
        }

        /** The current entry's encoded internal key. Only while {@link #isValid}. */
        byte[] key() {
            requireValid();
            return key;
        }

        /** The current entry's value. Only while {@link #isValid}. */
        Bytes value() {
            requireValid();
            return Bytes.copyOf(contents, valueOffset, valueLength);
        }

        /** Moves to the first entry. */
        void seekToFirst() {
            startAt(0);
            readEntry();
        }

        /** Moves to the next entry, or becomes invalid after the last. */
        void next() {
            requireValid();
            readEntry();
        }

        /**
         * Moves to the first entry whose key is at or after {@code target}, or becomes invalid if there is
         * none.
         *
         * <p>Binary search over the restart points finds the last one whose key is before the target; the
         * answer lies after it, within about one restart interval.
         */
        void seek(byte[] target) {
            int low = 0;
            int high = restartCount - 1;
            while (low < high) {
                int middle = (low + high + 1) >>> 1;
                startAt(middle);
                readEntry();
                if (InternalKey.compareEncoded(key, target) < 0) {
                    low = middle;
                } else {
                    high = middle - 1;
                }
            }
            startAt(low);
            readEntry();
            while (valid && InternalKey.compareEncoded(key, target) < 0) {
                readEntry();
            }
        }

        private void startAt(int restartIndex) {
            next = restartOffset(restartIndex);
            key = new byte[0];
            valid = false;
        }

        /** Decodes the entry at {@code next}, or becomes invalid at the end of the entries. */
        private void readEntry() {
            if (next >= restartsStart) {
                valid = false;
                next = restartsStart;
                return;
            }
            ByteReader reader = new ByteReader(contents, next, restartsStart - next);
            int shared = reader.readVarInt();
            int unshared = reader.readVarInt();
            int valueLength = reader.readVarInt();
            if (shared > key.length) {
                throw new DecodeException("entry shares " + shared + " bytes with a key of " + key.length);
            }
            if (unshared > reader.remaining() || valueLength > reader.remaining() - unshared) {
                throw new DecodeException("entry at offset " + next + " runs past the end of the block");
            }
            if (shared + unshared <= InternalKey.TRAILER_BYTES) {
                throw new DecodeException("entry at offset " + next + " has a key too short to be an internal key");
            }
            byte[] newKey = new byte[shared + unshared];
            System.arraycopy(key, 0, newKey, 0, shared);
            System.arraycopy(contents, reader.position(), newKey, shared, unshared);
            key = newKey;
            this.valueOffset = reader.position() + unshared;
            this.valueLength = valueLength;
            next = valueOffset + valueLength;
            valid = true;
        }

        private void requireValid() {
            if (!valid) {
                throw new IllegalStateException("the cursor is not on an entry");
            }
        }
    }
}
