package io.tarsdb.envreal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.DecodeException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

/** design 11.1: frames are lossless, and damage is always caught (design 14.2). */
class FramesTest {

    @Property
    void anySequenceOfMessagesSurvivesWritingThenReading(@ForAll @Size(max = 8) List<byte[]> messages)
            throws IOException {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        Frames.Handshake hello = new Frames.Handshake(Frames.PROTOCOL_VERSION, 0x1234_5678_9abc_def0L, 3);
        wire.write(Frames.handshake(hello));
        for (byte[] message : messages) {
            wire.write(Frames.message(message));
        }
        ByteArrayInputStream in = new ByteArrayInputStream(wire.toByteArray());
        assertEquals(hello, Frames.readHandshake(in));
        for (byte[] message : messages) {
            assertArrayEquals(message, Frames.readMessage(in));
        }
        assertThrows(EOFException.class, () -> Frames.read(in), "a clean end between frames");
    }

    @Property
    void anyFlippedBitIsCaught(
            @ForAll @Size(min = 1, max = 64) byte[] message, @ForAll @IntRange(min = 0, max = 1 << 20) int where) {
        byte[] frame = Frames.message(message);
        int bit = where % (frame.length * 8);
        frame[bit / 8] ^= (byte) (1 << (bit % 8));
        // A flip in the length is caught as a bad length, a bad checksum or a cut-off frame; anywhere else by
        // the checksum. Never as a good frame.
        Exception e = assertThrows(Exception.class, () -> Frames.read(new ByteArrayInputStream(frame)), "bit " + bit);
        assertTrue(e instanceof IOException || e instanceof DecodeException, "bit " + bit + ": " + e);
    }

    @Test
    void aFrameCutOffInTheMiddleIsNotACleanEnd() {
        byte[] frame = Frames.message(new byte[] {1, 2, 3});
        byte[] cut = Arrays.copyOf(frame, frame.length - 1);
        IOException e = assertThrows(IOException.class, () -> Frames.read(new ByteArrayInputStream(cut)));
        assertEquals("connection closed in the middle of a frame", e.getMessage());
    }

    @Test
    void aLengthOverTheLimitIsRefusedBeforeAnythingIsRead() {
        byte[] header = {(byte) 0xff, (byte) 0xff, (byte) 0xff, 0x00}; // 16 MiB
        assertThrows(DecodeException.class, () -> Frames.read(new ByteArrayInputStream(header)));
        assertThrows(IllegalArgumentException.class, () -> Frames.message(new byte[Frames.MAX_FRAME_BYTES]));
    }

    @Test
    void theFirstFrameMustBeAHandshakeAndOnlyTheFirst() throws IOException {
        assertThrows(
                DecodeException.class,
                () -> Frames.readHandshake(new ByteArrayInputStream(Frames.message(new byte[] {1}))));
        byte[] hello = Frames.handshake(new Frames.Handshake(1, 1, 0));
        assertThrows(DecodeException.class, () -> Frames.readMessage(new ByteArrayInputStream(hello)));
    }
}
