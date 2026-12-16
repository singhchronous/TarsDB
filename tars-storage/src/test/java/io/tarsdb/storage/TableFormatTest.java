package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.tarsdb.common.DecodeException;
import io.tarsdb.storage.TableFormat.BlockHandle;
import io.tarsdb.storage.TableFormat.Footer;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

/** Block trailers catch any change; the footer reads back and refuses anything inconsistent (design 6.5). */
class TableFormatTest {

    private static byte[] withTrailer(byte[] block) {
        byte[] trailer = TableFormat.trailer(block);
        byte[] out = new byte[block.length + trailer.length];
        System.arraycopy(block, 0, out, 0, block.length);
        System.arraycopy(trailer, 0, out, block.length, trailer.length);
        return out;
    }

    @Property
    void anyFlippedBitInABlockOrTrailerIsCaught(@ForAll byte[] block, @ForAll @IntRange(max = 1 << 20) int where) {
        byte[] stored = withTrailer(block);
        assertEquals("", TableFormat.checkBlock(stored));
        int bit = where % (stored.length * 8);
        stored[bit / 8] ^= (byte) (1 << (bit % 8));
        // CRC32C detects every single-bit error.
        assertEquals(false, TableFormat.checkBlock(stored).isEmpty());
    }

    @Property
    void footerRoundTrips(
            @ForAll @IntRange(min = 0, max = 1 << 30) int dataEnd,
            @ForAll @IntRange(min = 0, max = 1 << 20) int filterSize,
            @ForAll @IntRange(min = 0, max = 1 << 20) int propertiesSize,
            @ForAll @IntRange(min = 0, max = 1 << 20) int indexSize) {
        BlockHandle filter = new BlockHandle(dataEnd, filterSize);
        BlockHandle properties = new BlockHandle(filter.end(), propertiesSize);
        BlockHandle index = new BlockHandle(properties.end(), indexSize);
        Footer footer = new Footer(filter, properties, index);
        long fileSize = index.end() + TableFormat.FOOTER_BYTES;
        assertEquals(footer, TableFormat.decodeFooter(TableFormat.encodeFooter(footer), fileSize));
    }

    @Test
    void footerChecksMagicChecksumAndLayout() {
        Footer footer = new Footer(new BlockHandle(0, 10), new BlockHandle(15, 10), new BlockHandle(30, 10));
        long size = 45 + TableFormat.FOOTER_BYTES;
        byte[] good = TableFormat.encodeFooter(footer);

        byte[] badMagic = good.clone();
        badMagic[63] ^= 1;
        assertThrows(DecodeException.class, () -> TableFormat.decodeFooter(badMagic, size));

        byte[] badField = good.clone();
        badField[3] ^= 1;
        assertThrows(DecodeException.class, () -> TableFormat.decodeFooter(badField, size));

        // A file of a different size than the handles describe.
        assertThrows(DecodeException.class, () -> TableFormat.decodeFooter(good, size + 1));
    }
}
