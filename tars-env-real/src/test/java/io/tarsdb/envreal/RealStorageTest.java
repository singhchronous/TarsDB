package io.tarsdb.envreal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.env.Storage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The {@link Storage} contract on real files: the same behaviour the simulated disk gives the engine. */
class RealStorageTest {

    @TempDir
    Path root;

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(Storage storage, String path) throws IOException {
        try (Storage.ReadableFile file = storage.openRead(path)) {
            byte[] data = new byte[(int) file.size()];
            assertEquals(data.length, file.read(0, data, 0, data.length));
            return new String(data, StandardCharsets.UTF_8);
        }
    }

    @Test
    void filesAreWrittenAppendedReadAndListedInOrder() throws IOException {
        Storage storage = new RealStorage(root);
        storage.createDirectory("engine");
        storage.syncDirectory("");
        try (Storage.WritableFile file = storage.create("engine/b.log")) {
            file.write(bytes("hello "));
            file.sync(true);
            assertEquals(6, file.size());
        }
        try (Storage.WritableFile file = storage.openAppend("engine/b.log")) {
            file.write(bytes("world"));
            file.sync(false);
        }
        storage.create("engine/a.log").close();
        storage.syncDirectory("engine");

        assertEquals("hello world", read(storage, "engine/b.log"));
        assertEquals(11, storage.size("engine/b.log"));
        assertEquals(List.of("a.log", "b.log"), storage.list("engine"));
        assertThrows(IOException.class, () -> storage.create("engine/a.log"), "create must not overwrite");
        try (Storage.ReadableFile file = storage.openRead("engine/b.log")) {
            byte[] tail = new byte[10];
            assertEquals(5, file.read(6, tail, 0, 10), "a read past the end is short");
        }
    }

    @Test
    void renameReplacesLinkSharesContentsDeleteRemovesAndTruncateCuts() throws IOException {
        Storage storage = new RealStorage(root);
        try (Storage.WritableFile file = storage.create("new")) {
            file.write(bytes("new contents"));
        }
        try (Storage.WritableFile file = storage.create("CURRENT")) {
            file.write(bytes("old"));
        }
        storage.rename("new", "CURRENT");
        assertEquals("new contents", read(storage, "CURRENT"));
        assertFalse(storage.exists("new"));

        storage.link("CURRENT", "linked");
        storage.delete("CURRENT");
        assertEquals("new contents", read(storage, "linked"), "a hard link outlives the original name");

        try (Storage.WritableFile file = storage.openAppend("linked")) {
            file.truncate(3);
        }
        assertEquals("new", read(storage, "linked"));
    }

    /** Writes at a position go where they are told, also in a file reopened later (ADR 0060). */
    @Test
    void writesAtAPositionOverwriteInPlace() throws IOException {
        Storage storage = new RealStorage(root);
        try (Storage.WritableFile file = storage.create("log")) {
            file.write(new byte[6]);
            file.writeAt(1, new byte[] {9, 8, 7, 6}, 1, 2);
            file.sync(false);
        }
        try (Storage.WritableFile file = storage.openAppend("log")) {
            file.writeAt(4, new byte[] {5}, 0, 1);
            file.write(new byte[] {4});
            file.sync(false);
        }
        assertArrayEquals(new byte[] {0, 8, 7, 0, 5, 0, 4}, Files.readAllBytes(root.resolve("log")));
    }

    @Test
    void aLockIsExclusiveUntilClosed() throws IOException {
        Storage storage = new RealStorage(root);
        Storage.Lock lock = storage.lock("LOCK");
        assertThrows(IOException.class, () -> new RealStorage(root).lock("LOCK"));
        lock.close();
        storage.lock("LOCK").close();
    }

    @Test
    void pathsCannotLeaveTheDataDirectory() throws IOException {
        Storage storage = new RealStorage(root);
        for (String bad : List.of("/etc/passwd", "../outside", "engine/../../x", "./x", "a\\b")) {
            assertThrows(IOException.class, () -> storage.exists(bad), bad);
        }
        assertTrue(storage.exists(""));
    }
}
