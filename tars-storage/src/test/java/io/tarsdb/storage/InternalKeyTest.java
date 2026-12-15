package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import java.util.ArrayList;
import java.util.List;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.LongRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

/** Internal key order: user key ascending, then newest first (design 6.2). */
class InternalKeyTest {

    private static InternalKey key(String user, long sequence, ValueType type) {
        return new InternalKey(Bytes.ofUtf8(user), sequence, type);
    }

    @Test
    void newestVersionOfAKeyComesFirst() {
        List<InternalKey> keys = new ArrayList<>(List.of(
                key("b", 1, ValueType.PUT),
                key("a", 5, ValueType.DELETE),
                key("a", 9, ValueType.PUT),
                key("b", 7, ValueType.PUT)));
        keys.sort(null);
        assertEquals(
                List.of(
                        key("a", 9, ValueType.PUT),
                        key("a", 5, ValueType.DELETE),
                        key("b", 7, ValueType.PUT),
                        key("b", 1, ValueType.PUT)),
                keys);
    }

    @Property
    void seekNewestSortsBeforeEveryVersionOfItsKey(
            @ForAll @Size(min = 1, max = 8) byte[] user,
            @ForAll @LongRange(max = InternalKey.MAX_SEQUENCE) long sequence) {
        Bytes userKey = Bytes.copyOf(user);
        InternalKey seek = InternalKey.seekNewest(userKey);
        assertTrue(seek.compareTo(new InternalKey(userKey, sequence, ValueType.PUT)) <= 0);
        assertTrue(seek.compareTo(new InternalKey(userKey, sequence, ValueType.DELETE)) < 0);
    }

    @Property
    void orderIsConsistentWithEquals(
            @ForAll @Size(max = 3) byte[] a,
            @ForAll @LongRange(max = 3) long s,
            @ForAll ValueType t,
            @ForAll @Size(max = 3) byte[] b,
            @ForAll @LongRange(max = 3) long u,
            @ForAll ValueType v) {
        InternalKey first = new InternalKey(Bytes.copyOf(a), s, t);
        InternalKey second = new InternalKey(Bytes.copyOf(b), u, v);
        assertEquals(first.equals(second), first.compareTo(second) == 0);
        assertEquals(Integer.signum(first.compareTo(second)), -Integer.signum(second.compareTo(first)));
    }

    @Test
    void sequenceMustFitInSevenBytes() {
        assertThrows(IllegalArgumentException.class, () -> key("a", InternalKey.MAX_SEQUENCE + 1, ValueType.PUT));
        assertThrows(IllegalArgumentException.class, () -> key("a", -1, ValueType.PUT));
    }

    @Test
    void valueTypeCodesMatchTheDesign() {
        assertEquals(0, ValueType.DELETE.code());
        assertEquals(1, ValueType.PUT.code());
        assertEquals(ValueType.PUT, ValueType.fromCode(1));
        assertThrows(IllegalArgumentException.class, () -> ValueType.fromCode(2));
    }
}
