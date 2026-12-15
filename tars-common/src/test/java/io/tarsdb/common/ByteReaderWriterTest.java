package io.tarsdb.common;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

class ByteReaderWriterTest {

    @Test
    void fixedWidthIsLittleEndian() {
        byte[] encoded = new ByteWriter().writeFixed32(0x0A0B0C0D).toByteArray();
        assertArrayEquals(new byte[] {0x0D, 0x0C, 0x0B, 0x0A}, encoded);
    }

    @Test
    void readingPastTheEndThrows() {
        ByteReader reader = new ByteReader(new byte[] {1, 2, 3});
        assertThrows(DecodeException.class, reader::readFixed32);
        assertEquals(0, reader.position(), "a failed read must not move the position");
    }

    @Test
    void lengthPrefixLongerThanDataThrows() {
        byte[] lying =
                new ByteWriter().writeVarInt(100).writeBytes(new byte[] {1, 2}).toByteArray();
        assertThrows(DecodeException.class, () -> new ByteReader(lying).readLengthPrefixed());
    }

    @Test
    void readerRespectsItsWindow() {
        byte[] data = {9, 1, 2, 9};
        ByteReader reader = new ByteReader(data, 1, 2);
        assertEquals(1, reader.readByte());
        assertEquals(2, reader.readByte());
        assertTrue(reader.isAtEnd());
        assertThrows(DecodeException.class, reader::readByte);
    }

    /** One field of a mixed record: what kind it is and its value. */
    sealed interface Field {
        record U8(int value) implements Field {}

        record F32(int value) implements Field {}

        record F64(long value) implements Field {}

        record Var(long value) implements Field {}

        record Blob(byte[] value) implements Field {}
    }

    @Provide
    Arbitrary<List<Field>> records() {
        Arbitrary<Field> field = Arbitraries.oneOf(
                Arbitraries.integers().between(0, 255).map(Field.U8::new),
                Arbitraries.integers().map(Field.F32::new),
                Arbitraries.longs().map(Field.F64::new),
                Arbitraries.longs().map(Field.Var::new),
                Arbitraries.bytes().array(byte[].class).ofMaxSize(64).map(Field.Blob::new));
        return field.list().ofMaxSize(30);
    }

    /** Whatever sequence of fields is written, reading the same sequence returns the same values. */
    @Property
    void anyRecordRoundTrips(@ForAll("records") List<Field> fields) {
        ByteWriter writer = new ByteWriter(0);
        for (Field f : fields) {
            switch (f) {
                case Field.U8 u -> writer.writeByte(u.value());
                case Field.F32 i -> writer.writeFixed32(i.value());
                case Field.F64 l -> writer.writeFixed64(l.value());
                case Field.Var v -> writer.writeVarLong(v.value());
                case Field.Blob b -> writer.writeLengthPrefixed(Bytes.copyOf(b.value()));
            }
        }
        ByteReader reader = new ByteReader(writer.toByteArray());
        for (Field f : fields) {
            switch (f) {
                case Field.U8 u -> assertEquals(u.value(), reader.readByte());
                case Field.F32 i -> assertEquals(i.value(), reader.readFixed32());
                case Field.F64 l -> assertEquals(l.value(), reader.readFixed64());
                case Field.Var v -> assertEquals(v.value(), reader.readVarLong());
                case Field.Blob b -> assertEquals(Bytes.copyOf(b.value()), reader.readLengthPrefixed());
            }
        }
        assertTrue(reader.isAtEnd());
    }

    /** Cutting a record short never reads garbage silently: it either still parses a prefix or throws. */
    @Property
    void truncatedInputNeverReadsOutOfBounds(@ForAll("records") List<Field> fields, @ForAll int cutSeed) {
        ByteWriter writer = new ByteWriter();
        fields.forEach(f -> {
            if (f instanceof Field.Blob b) {
                writer.writeLengthPrefixed(Bytes.copyOf(b.value()));
            } else if (f instanceof Field.Var v) {
                writer.writeVarLong(v.value());
            }
        });
        byte[] full = writer.toByteArray();
        if (full.length == 0) {
            return;
        }
        byte[] cut = Arrays.copyOf(full, Math.floorMod(cutSeed, full.length));
        ByteReader reader = new ByteReader(cut);
        try {
            for (Field f : fields) {
                if (f instanceof Field.Blob) {
                    reader.readLengthPrefixed();
                } else if (f instanceof Field.Var) {
                    reader.readVarLong();
                }
            }
        } catch (DecodeException expected) {
            // The only acceptable failure.
        }
        assertTrue(reader.position() <= cut.length);
    }

    @Test
    void writerGrowsPastInitialCapacity() {
        ByteWriter writer = new ByteWriter(1);
        byte[] big = new byte[10_000];
        Arrays.fill(big, (byte) 7);
        writer.writeBytes(big).writeFixed64(42);
        assertEquals(10_008, writer.size());
        ByteReader reader = new ByteReader(writer.toByteArray());
        assertArrayEquals(big, reader.readBytes(10_000));
        assertEquals(42, reader.readFixed64());
    }
}
