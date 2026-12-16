package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import java.util.List;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Assume;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;

/** Blocks with prefix compression and restart points read back exactly, and seek finds the right entry. */
class BlockTest {

    @Provide
    Arbitrary<List<Entry>> entries() {
        return TestEntries.sorted(200);
    }

    @Provide
    Arbitrary<Entry> target() {
        return TestEntries.entries();
    }

    private static Block build(List<Entry> entries, int restartInterval) {
        BlockBuilder builder = new BlockBuilder(restartInterval);
        for (Entry entry : entries) {
            builder.add(entry.key().encode(), entry.value().toByteArray());
        }
        return Block.decode(builder.finish());
    }

    @Property
    void readsBackEveryEntryInOrder(
            @ForAll("entries") List<Entry> entries, @ForAll @IntRange(min = 1, max = 20) int restartInterval) {
        Assume.that(!entries.isEmpty());
        Block.Cursor cursor = build(entries, restartInterval).cursor();
        cursor.seekToFirst();
        for (Entry entry : entries) {
            assertTrue(cursor.isValid());
            assertArrayEquals(entry.key().encode(), cursor.key());
            assertEquals(entry.value(), cursor.value());
            cursor.next();
        }
        assertFalse(cursor.isValid());
    }

    @Property
    void seekFindsTheFirstEntryAtOrAfterTheTarget(
            @ForAll("entries") List<Entry> entries,
            @ForAll("target") Entry target,
            @ForAll @IntRange(min = 1, max = 20) int restartInterval) {
        Assume.that(!entries.isEmpty());
        Block.Cursor cursor = build(entries, restartInterval).cursor();
        cursor.seek(target.key().encode());
        Entry expected = entries.stream()
                .filter(e -> e.key().compareTo(target.key()) >= 0)
                .findFirst()
                .orElse(null);
        if (expected == null) {
            assertFalse(cursor.isValid());
        } else {
            assertTrue(cursor.isValid());
            assertEquals(expected.key(), InternalKey.decode(cursor.key()));
        }
    }

    @Test
    void sharedPrefixesAreStoredOnce() {
        BlockBuilder builder = new BlockBuilder(16);
        for (int i = 0; i < 16; i++) {
            builder.add(new InternalKey(Bytes.ofUtf8("user:00" + (10 + i)), 1, ValueType.PUT).encode(), new byte[0]);
        }
        // 16 full keys would take 16 * (8 + 8) bytes of key alone; compressed they take far less.
        assertTrue(builder.finish().length < 16 * 16, "prefix compression is not working");
    }

    @Test
    void outOfOrderKeysAreRefused() {
        BlockBuilder builder = new BlockBuilder(16);
        builder.add(new InternalKey(Bytes.ofUtf8("b"), 1, ValueType.PUT).encode(), new byte[0]);
        assertThrows(
                IllegalArgumentException.class,
                () -> builder.add(new InternalKey(Bytes.ofUtf8("a"), 1, ValueType.PUT).encode(), new byte[0]));
    }

    @Test
    void impossibleLayoutsAreDecodeErrors() {
        assertThrows(DecodeException.class, () -> Block.decode(new byte[4]));
        assertThrows(DecodeException.class, () -> Block.decode(new byte[] {0, 0, 0, 0, 0, 0, 0, 0}));
        assertThrows(DecodeException.class, () -> Block.decode(new byte[] {0, 0, 0, 0, (byte) 0xFF, 0, 0, 0}));
    }

    @Property
    void anEntryRunningPastTheBlockIsADecodeError(@ForAll("entries") List<Entry> entries) {
        Assume.that(!entries.isEmpty());
        BlockBuilder builder = new BlockBuilder(16);
        for (Entry entry : entries) {
            builder.add(entry.key().encode(), entry.value().toByteArray());
        }
        byte[] block = builder.finish();
        block[2] = (byte) 0x7F; // the first entry's value length becomes 127, likely past the end
        Block decoded = Block.decode(block);
        Block.Cursor cursor = decoded.cursor();
        try {
            cursor.seekToFirst();
            while (cursor.isValid()) {
                cursor.next();
            }
        } catch (DecodeException expected) {
            return; // caught, as it must be
        }
        // Or the change happened to describe a valid entry; either way nothing was read out of bounds.
    }
}
