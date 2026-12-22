package io.tarsdb.sim;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.env.Storage;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The simulated disk keeps exactly the promises of the {@link Storage} contract and no more (design 12.4).
 * Crash outcomes are random, so each property is checked over many seeds, and the tests also confirm that
 * every allowed outcome actually happens: a crash model that never tears a write would test nothing.
 */
class SimDiskTest {

    private static final byte[] A = {1, 2, 3, 4};
    private static final byte[] B = {5, 6, 7, 8, 9, 10};

    private static SimDisk disk(long seed) {
        return new SimDisk(new SplitMix64(seed), SimDisk.Faults.none(), new Trace());
    }

    private static byte[] read(SimDisk disk, String path) throws IOException {
        try (Storage.ReadableFile file = disk.openRead(path)) {
            byte[] data = new byte[(int) file.size()];
            int read = data.length == 0 ? 0 : file.read(0, data, 0, data.length);
            assertEquals(data.length, read);
            return data;
        }
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] both = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, both, first.length, second.length);
        return both;
    }

    /** A write at a position replaces bytes in place, a gap reads as zeros, and a crash keeps what was synced. */
    @Test
    void writesAtAPositionOverwriteAndFillGapsWithZeros() throws IOException {
        SimDisk disk = disk(1);
        try (Storage.WritableFile file = disk.create("f")) {
            file.write(new byte[8]);
            file.writeAt(2, A, 0, A.length); // over zeros, as the log writes records (ADR 0060)
            file.truncate(4);
            file.writeAt(6, B, 0, 2); // past the end: bytes 4 and 5 read as zeros again
            file.sync(false);
        }
        disk.syncDirectory("");
        byte[] expected = {0, 0, 1, 2, 0, 0, 5, 6};
        assertArrayEquals(expected, read(disk, "f"));
        disk.crash();
        assertArrayEquals(expected, read(disk, "f"));
    }

    @Test
    void syncedBytesSurviveAndUnsyncedBytesSurviveOnlyAsAPrefix() throws IOException {
        boolean sawNone = false;
        boolean sawTorn = false;
        boolean sawAll = false;
        for (long seed = 1; seed <= 300; seed++) {
            SimDisk disk = disk(seed);
            Storage.WritableFile file = disk.create("f");
            disk.syncDirectory("");
            file.write(A);
            file.sync(false);
            file.write(B); // never synced
            disk.crash();

            byte[] after = read(disk, "f");
            byte[] everything = concat(A, B);
            assertTrue(after.length >= A.length, "synced bytes lost");
            assertArrayEquals(Arrays.copyOf(everything, after.length), after, "not a prefix");
            sawNone |= after.length == A.length;
            sawTorn |= after.length > A.length && after.length < everything.length;
            sawAll |= after.length == everything.length;
        }
        assertTrue(sawNone && sawTorn && sawAll, "every outcome must occur: none, torn, all");
    }

    @Test
    void aSyncedFileCanVanishIfItsDirectoryWasNotSynced() throws IOException {
        boolean vanished = false;
        boolean kept = false;
        for (long seed = 1; seed <= 100; seed++) {
            SimDisk disk = disk(seed);
            Storage.WritableFile file = disk.create("f");
            file.write(A);
            file.sync(true); // the contents are safe, but the name is not
            disk.crash();
            vanished |= !disk.exists("f");
            kept |= disk.exists("f");
        }
        assertTrue(vanished && kept);

        for (long seed = 1; seed <= 100; seed++) {
            SimDisk disk = disk(seed);
            Storage.WritableFile file = disk.create("f");
            file.write(A);
            file.sync(true);
            disk.syncDirectory("");
            disk.crash();
            assertArrayEquals(A, read(disk, "f"));
        }
    }

    @Test
    void newDirectoryNeedsItsParentSynced() throws IOException {
        boolean vanished = false;
        for (long seed = 1; seed <= 50; seed++) {
            SimDisk disk = disk(seed);
            disk.createDirectory("engine");
            disk.syncDirectory("engine");
            disk.crash();
            vanished |= !disk.exists("engine");
        }
        assertTrue(vanished);
    }

    @Test
    void renameIsAtomic() throws IOException {
        boolean sawOld = false;
        boolean sawNew = false;
        for (long seed = 1; seed <= 100; seed++) {
            SimDisk disk = disk(seed);
            Storage.WritableFile current = disk.create("CURRENT");
            current.write(A);
            current.sync(false);
            disk.syncDirectory("");
            Storage.WritableFile temp = disk.create("CURRENT.tmp");
            temp.write(B);
            temp.sync(false);
            disk.rename("CURRENT.tmp", "CURRENT"); // directory not synced
            disk.crash();

            byte[] after = read(disk, "CURRENT"); // always exists: the old or the new file, never neither
            assertTrue(Arrays.equals(A, after) || Arrays.equals(B, after));
            sawOld |= Arrays.equals(A, after);
            sawNew |= Arrays.equals(B, after);
        }
        assertTrue(sawOld && sawNew);
    }

    @Test
    void aFailedSyncLosesTheDataEvenIfALaterSyncSucceeds() throws IOException {
        // design 7.7: after a failed fsync Linux may mark the pages clean, so the next fsync "succeeds"
        // without writing them. That is why the node must stop instead of retrying.
        SimDisk disk = disk(1);
        Storage.WritableFile file = disk.create("f");
        disk.syncDirectory("");
        file.write(A);
        disk.setFaults(new SimDisk.Faults(0, 1.0));
        assertThrows(IOException.class, () -> file.sync(false));
        disk.setFaults(SimDisk.Faults.none());
        file.sync(false); // succeeds, but A is no longer waiting to be written
        assertArrayEquals(A, read(disk, "f")); // reads still see it, from memory
        disk.crash();
        assertArrayEquals(new byte[0], read(disk, "f"));
    }

    @Test
    void crashBeforeAChosenOperation() throws IOException {
        SimDisk disk = disk(1);
        Storage.WritableFile file = disk.create("f");
        disk.crashBeforeOperation(2);
        file.write(A); // operation 1 happens
        assertThrows(SimulatedCrash.class, () -> file.sync(false)); // operation 2 does not
        disk.crash();
        assertThrows(IllegalStateException.class, () -> file.write(B), "a dead process's handle must not work");
    }

    @Test
    void zeroFilledTornWrite() throws IOException {
        boolean sawZeros = false;
        for (long seed = 1; seed <= 300; seed++) {
            SimDisk disk = new SimDisk(new SplitMix64(seed), new SimDisk.Faults(1.0, 0), new Trace());
            Storage.WritableFile file = disk.create("f");
            disk.syncDirectory("");
            file.write(B);
            disk.crash();
            byte[] after = read(disk, "f");
            if (after.length == B.length && !Arrays.equals(after, B)) {
                sawZeros = true;
                int firstZero = 0;
                while (after[firstZero] == B[firstZero]) {
                    firstZero++;
                }
                for (int i = firstZero; i < after.length; i++) {
                    assertEquals(0, after[i], "after the cut, only zeros");
                }
            }
        }
        assertTrue(sawZeros);
    }

    @Test
    void namesAreListedInOrderAndLocksAreExclusive() throws IOException {
        SimDisk disk = disk(1);
        disk.createDirectory("d");
        disk.syncDirectory(""); // or the crash below may take "d" with it
        disk.create("d/b").close();
        disk.create("d/a").close();
        disk.create("d/c").close();
        assertEquals(List.of("a", "b", "c"), disk.list("d"));

        Storage.Lock lock = disk.lock("d/LOCK");
        assertThrows(IOException.class, () -> disk.lock("d/LOCK"));
        lock.close();
        disk.lock("d/LOCK").close();

        disk.lock("d/LOCK");
        disk.crash(); // a dead process holds no locks
        disk.lock("d/LOCK");
    }

    @Test
    void fullyDurableOnlyAfterFileAndDirectorySyncs() throws IOException {
        SimDisk disk = disk(1);
        Storage.WritableFile file = disk.create("f");
        file.write(A);
        assertFalse(disk.isFullyDurable());
        file.sync(false);
        assertFalse(disk.isFullyDurable()); // the name is still pending
        disk.syncDirectory("");
        assertTrue(disk.isFullyDurable());
    }
}
