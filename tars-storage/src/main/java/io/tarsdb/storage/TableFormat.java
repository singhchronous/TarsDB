package io.tarsdb.storage;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.Crc32c;
import io.tarsdb.common.DecodeException;

/**
 * The fixed parts of the SSTable format: block trailers, block handles and the footer (design 6.5, ADR 0030).
 *
 * <p>An SSTable, front to back:
 *
 * <pre>
 *   data block 0 | data block 1 | ... | filter block | properties block | index block | footer (64 bytes)
 * </pre>
 *
 * <p>Every block is followed by a 5-byte <b>trailer</b>: a compression type (always 0, none, in version 1)
 * and a CRC32C over the block's bytes and the type byte. Every byte of the file is covered by some checksum,
 * so damage anywhere is detected when that part is read.
 *
 * <p>The <b>footer</b> is the only part at a known place, the end of the file, so a reader starts there:
 *
 * <pre>
 *   offset  size
 *    0      12   filter block handle      (offset: 8 bytes, size: 4 bytes)
 *   12      12   properties block handle
 *   24      12   index block handle
 *   36       4   format version (1)
 *   40      12   reserved, zero
 *   52       4   CRC32C of bytes 0 to 51
 *   56       8   magic number "TARSSST1"
 * </pre>
 *
 * <p>All integers are little-endian (ADR 0017). Handle sizes exclude the trailer.
 */
final class TableFormat {

    static final int FOOTER_BYTES = 64;
    static final int TRAILER_BYTES = 5;
    static final int FORMAT_VERSION = 1;
    static final int NO_COMPRESSION = 0;

    /** "TARSSST1" read as a little-endian number, so the file ends with those ASCII bytes. */
    static final long MAGIC = 0x3154535353524154L;

    private static final int CHECKED_FOOTER_BYTES = 52;

    private TableFormat() {}

    /**
     * Where a block sits in the file.
     *
     * @param offset first byte of the block
     * @param size bytes of the block, not counting its 5-byte trailer
     */
    record BlockHandle(long offset, int size) {
        BlockHandle {
            if (offset < 0 || size < 0) {
                throw new IllegalArgumentException("impossible block handle " + offset + "+" + size);
            }
        }

        /** The offset just past this block's trailer. */
        long end() {
            return offset + size + TRAILER_BYTES;
        }

        /** The index block's value for this data block: varint offset, varint size. */
        byte[] encode() {
            return new ByteWriter(16).writeVarLong(offset).writeVarInt(size).toByteArray();
        }

        static BlockHandle decode(Bytes value) {
            ByteReader reader = new ByteReader(value.toByteArray());
            long offset = reader.readVarLong();
            int size = reader.readVarInt();
            if (!reader.isAtEnd() || offset < 0) {
                throw new DecodeException("malformed block handle");
            }
            return new BlockHandle(offset, size);
        }
    }

    /** The three handles the footer holds. */
    record Footer(BlockHandle filter, BlockHandle properties, BlockHandle index) {}

    /** The 5-byte trailer for {@code block}. */
    static byte[] trailer(byte[] block) {
        int crc = new Crc32c().update(block).updateByte(NO_COMPRESSION).value();
        return new ByteWriter(TRAILER_BYTES)
                .writeByte(NO_COMPRESSION)
                .writeFixed32(crc)
                .toByteArray();
    }

    /**
     * Checks a block read together with its trailer and returns the block's own bytes.
     *
     * @param withTrailer the block followed by its 5-byte trailer
     * @return an empty string if the block is good, otherwise what is wrong with it
     */
    static String checkBlock(byte[] withTrailer) {
        int size = withTrailer.length - TRAILER_BYTES;
        int type = withTrailer[size] & 0xFF;
        if (type != NO_COMPRESSION) {
            return "unknown compression type " + type;
        }
        int stored = new ByteReader(withTrailer, size + 1, 4).readFixed32();
        int actual = new Crc32c().update(withTrailer, 0, size).updateByte(type).value();
        return stored == actual ? "" : "block checksum mismatch";
    }

    static byte[] encodeFooter(Footer footer) {
        ByteWriter out = new ByteWriter(FOOTER_BYTES);
        for (BlockHandle handle : new BlockHandle[] {footer.filter(), footer.properties(), footer.index()}) {
            out.writeFixed64(handle.offset()).writeFixed32(handle.size());
        }
        out.writeFixed32(FORMAT_VERSION);
        out.writeBytes(new byte[12]);
        byte[] checked = out.toByteArray();
        out.writeFixed32(Crc32c.of(checked, 0, CHECKED_FOOTER_BYTES));
        out.writeFixed64(MAGIC);
        return out.toByteArray();
    }

    /**
     * Reads the footer and checks that its handles lie inside the file, in order, without overlapping.
     *
     * @throws DecodeException if anything is wrong
     */
    static Footer decodeFooter(byte[] footer, long fileSize) {
        if (footer.length != FOOTER_BYTES) {
            throw new DecodeException("footer of " + footer.length + " bytes");
        }
        ByteReader reader = new ByteReader(footer);
        BlockHandle[] handles = new BlockHandle[3];
        for (int i = 0; i < 3; i++) {
            long offset = reader.readFixed64();
            int size = reader.readFixed32();
            if (offset < 0 || size < 0) {
                throw new DecodeException("footer handle " + i + " is negative");
            }
            handles[i] = new BlockHandle(offset, size);
        }
        int version = reader.readFixed32();
        reader.skip(12);
        int storedCrc = reader.readFixed32();
        long magic = reader.readFixed64();
        if (magic != MAGIC) {
            throw new DecodeException("not an SSTable: bad magic number");
        }
        if (storedCrc != Crc32c.of(footer, 0, CHECKED_FOOTER_BYTES)) {
            throw new DecodeException("footer checksum mismatch");
        }
        if (version != FORMAT_VERSION) {
            throw new DecodeException("unsupported SSTable format version " + version);
        }
        // Filter, properties and index follow one another and end exactly where the footer starts.
        long dataEnd = fileSize - FOOTER_BYTES;
        if (handles[0].end() != handles[1].offset()
                || handles[1].end() != handles[2].offset()
                || handles[2].end() != dataEnd) {
            throw new DecodeException("footer handles do not tile the file");
        }
        return new Footer(handles[0], handles[1], handles[2]);
    }
}
