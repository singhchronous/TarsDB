package io.tarsdb.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.DecodeException;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

/** The encoded form of an internal key decodes back and sorts exactly like the key itself (design 6.5). */
class InternalKeyEncodingTest {

    @Provide
    Arbitrary<Entry> entry() {
        return TestEntries.entries();
    }

    @Property
    void encodeThenDecodeReturnsTheKey(@ForAll("entry") Entry entry) {
        assertEquals(entry.key(), InternalKey.decode(entry.key().encode()));
    }

    @Property
    void encodedOrderMatchesKeyOrder(@ForAll("entry") Entry a, @ForAll("entry") Entry b) {
        int expected = Integer.signum(a.key().compareTo(b.key()));
        int actual = Integer.signum(
                InternalKey.compareEncoded(a.key().encode(), b.key().encode()));
        assertEquals(expected, actual);
    }

    @Test
    void largestSequenceStillSortsNewestFirst() {
        // seq << 8 sets the top bit here; a signed comparison would put it last.
        InternalKey newest = new InternalKey(Bytes.ofUtf8("k"), InternalKey.MAX_SEQUENCE, ValueType.PUT);
        InternalKey oldest = new InternalKey(Bytes.ofUtf8("k"), 1, ValueType.PUT);
        assertEquals(-1, Integer.signum(InternalKey.compareEncoded(newest.encode(), oldest.encode())));
    }

    @Test
    void rejectsTooShortAndUnknownType() {
        assertThrows(DecodeException.class, () -> InternalKey.decode(new byte[8]));
        byte[] bad = new InternalKey(Bytes.ofUtf8("k"), 3, ValueType.PUT).encode();
        bad[1] = 7; // the type byte comes first in the little-endian trailer
        assertThrows(DecodeException.class, () -> InternalKey.decode(bad));
    }
}
