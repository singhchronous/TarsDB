package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import java.util.List;
import java.util.Map;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.LongRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

/** Write batches and their log encoding (design 6.1, 6.4). */
class WriteBatchTest {

    private static Bytes b(String text) {
        return Bytes.ofUtf8(text);
    }

    @Test
    void lastOperationOnAKeyWinsAndOpsAreInKeyOrder() {
        WriteBatch batch = WriteBatch.builder()
                .put(b("z"), b("1"))
                .put(b("a"), b("2"))
                .delete(b("z"))
                .build();
        assertEquals(List.of(new WriteBatch.Put(b("a"), b("2")), new WriteBatch.Delete(b("z"))), batch.ops());
    }

    @Test
    void keyAndValueLimits() {
        assertThrows(IllegalArgumentException.class, () -> new WriteBatch.Delete(Bytes.EMPTY));
        assertThrows(IllegalArgumentException.class, () -> new WriteBatch.Delete(Bytes.copyOf(new byte[1025])));
        new WriteBatch.Delete(Bytes.copyOf(new byte[1024])); // exactly 1 KiB is allowed (design 3.6)
        assertThrows(
                IllegalArgumentException.class,
                () -> new WriteBatch.Put(b("k"), Bytes.copyOf(new byte[WriteBatch.MAX_VALUE_BYTES + 1])));
    }

    @Property
    void encodeThenDecodeReturnsTheOriginal(
            @ForAll @Size(max = 10) Map<@Size(min = 1, max = 12) byte[], @Size(max = 20) byte[]> puts,
            @ForAll @Size(max = 5) List<@Size(min = 1, max = 12) byte[]> deletes,
            @ForAll @LongRange(min = 1, max = InternalKey.MAX_SEQUENCE) long sequence) {
        WriteBatch.Builder builder = WriteBatch.builder();
        puts.forEach((key, value) -> builder.put(Bytes.copyOf(key), Bytes.copyOf(value)));
        deletes.forEach(key -> builder.delete(Bytes.copyOf(key)));
        WriteBatch batch = builder.build();

        WalRecords.Decoded decoded = WalRecords.decode(WalRecords.encode(sequence, batch));
        assertEquals(sequence, decoded.sequence());
        assertEquals(batch, decoded.batch());
    }

    @Test
    void decodeRejectsTrailingBytesAndRepeatedKeys() {
        Bytes valid = WalRecords.encode(5, WriteBatch.of(new WriteBatch.Delete(b("k"))));
        Bytes trailing = new ByteWriter().writeBytes(valid).writeByte(0).toBytes();
        assertThrows(DecodeException.class, () -> WalRecords.decode(trailing));

        Bytes repeated = new ByteWriter()
                .writeVarLong(5)
                .writeVarInt(2)
                .writeByte(ValueType.DELETE.code())
                .writeLengthPrefixed(b("k"))
                .writeByte(ValueType.DELETE.code())
                .writeLengthPrefixed(b("k"))
                .toBytes();
        assertThrows(DecodeException.class, () -> WalRecords.decode(repeated));
    }
}
