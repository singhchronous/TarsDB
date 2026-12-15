package io.tarsdb.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import org.junit.jupiter.api.Test;

class BytesTest {

    @Test
    void comparesUnsigned() {
        // As signed Java bytes, 0xFF is -1 and would sort first. Unsigned, it is 255 and sorts last.
        Bytes high = Bytes.copyOf(new byte[] {(byte) 0xFF});
        Bytes low = Bytes.copyOf(new byte[] {0x01});
        assertTrue(low.compareTo(high) < 0);
    }

    @Test
    void prefixSortsFirst() {
        assertTrue(Bytes.ofUtf8("ab").compareTo(Bytes.ofUtf8("abc")) < 0);
        assertTrue(Bytes.EMPTY.compareTo(Bytes.ofUtf8("a")) < 0);
    }

    @Test
    void copyOfIsDefensive() {
        byte[] source = {1, 2, 3};
        Bytes bytes = Bytes.copyOf(source);
        source[0] = 99;
        assertEquals(1, bytes.byteAt(0));
        bytes.toByteArray()[1] = 99;
        assertEquals(2, bytes.byteAt(1));
    }

    @Test
    void sliceAndPrefix() {
        Bytes key = Bytes.ofUtf8("session:42");
        assertEquals(Bytes.ofUtf8("42"), key.slice(8, 10));
        assertTrue(key.startsWith(Bytes.ofUtf8("session:")));
        assertFalse(key.startsWith(Bytes.ofUtf8("sessions")));
        assertTrue(key.startsWith(Bytes.EMPTY));
    }

    @Test
    void toStringEscapesNonPrintableBytes() {
        assertEquals(
                "Bytes[k\\x00\\xff]",
                Bytes.copyOf(new byte[] {'k', 0, (byte) 0xFF}).toString());
    }

    /** The comparator must be a consistent total order, or sorting and merging break (design 14.2). */
    @Property
    void compareIsAntisymmetric(@ForAll byte[] a, @ForAll byte[] b) {
        Bytes x = Bytes.copyOf(a);
        Bytes y = Bytes.copyOf(b);
        assertEquals(Integer.signum(x.compareTo(y)), -Integer.signum(y.compareTo(x)));
    }

    @Property
    void compareIsTransitive(@ForAll byte[] a, @ForAll byte[] b, @ForAll byte[] c) {
        Bytes x = Bytes.copyOf(a);
        Bytes y = Bytes.copyOf(b);
        Bytes z = Bytes.copyOf(c);
        if (x.compareTo(y) <= 0 && y.compareTo(z) <= 0) {
            assertTrue(x.compareTo(z) <= 0);
        }
    }

    @Property
    void compareIsConsistentWithEquals(@ForAll byte[] a, @ForAll byte[] b) {
        Bytes x = Bytes.copyOf(a);
        Bytes y = Bytes.copyOf(b);
        assertEquals(x.compareTo(y) == 0, x.equals(y));
        if (x.equals(y)) {
            assertEquals(x.hashCode(), y.hashCode());
        }
    }

    /** Matches the definition: first differing byte, compared as 0..255, decides; else shorter first. */
    @Property
    void compareMatchesUnsignedLexicographicDefinition(@ForAll byte[] a, @ForAll byte[] b) {
        int expected = 0;
        int common = Math.min(a.length, b.length);
        for (int i = 0; i < common && expected == 0; i++) {
            expected = Integer.compare(a[i] & 0xFF, b[i] & 0xFF);
        }
        if (expected == 0) {
            expected = Integer.compare(a.length, b.length);
        }
        assertEquals(Integer.signum(expected), Integer.signum(Bytes.copyOf(a).compareTo(Bytes.copyOf(b))));
    }

    /** Value-based hash: two equal sequences hash alike, on every run (design 5.4). */
    @Test
    void hashCodeIsStableAcrossRuns() {
        // Arrays.hashCode: ((1*31 + 97)*31 + 98)*31 + 99 = 126,145.
        assertEquals(126_145, Bytes.ofUtf8("abc").hashCode());
    }
}
