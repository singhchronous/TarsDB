package io.tarsdb.envreal;

import io.tarsdb.env.Storage;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * {@link Storage} on real files under one data directory (design 5.2, 11.3).
 *
 * <p>Each operation is the plain Java call with the POSIX meaning the interface documents: {@code sync} is
 * {@link FileChannel#force}, {@code syncDirectory} opens the directory and forces it (on Linux, an fsync of
 * the directory), {@code rename} is an atomic move, {@code link} a hard link, and the lock a {@link
 * FileLock} held for the life of the process.
 *
 * <p><b>macOS.</b> {@code force} there is an {@code fsync}, which pushes data to the drive but not
 * necessarily through the drive's own cache. Crash safety holds against an operating-system crash, but
 * fsync timings measured on macOS are not comparable with Linux, so benchmarks are published only from
 * Linux (ADR 0035).
 *
 * <p>Safe to call from several threads, as long as no two touch the same file at once, which the engine's
 * rules already guarantee (design 5.7).
 */
public final class RealStorage implements Storage {

    private final Path root;

    /** Storage rooted at {@code root}, which must already exist. */
    public RealStorage(Path root) throws IOException {
        if (!Files.isDirectory(root)) {
            throw new NoSuchFileException(root + " is not a directory");
        }
        this.root = root.toAbsolutePath().normalize();
    }

    /** The directory every path is relative to. */
    public Path root() {
        return root;
    }

    @Override
    public WritableFile create(String path) throws IOException {
        // Not APPEND: on Linux a positional write to a file opened for appending goes to the end (ADR 0060).
        return new RealWritableFile(
                FileChannel.open(resolve(path), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE));
    }

    @Override
    public WritableFile openAppend(String path) throws IOException {
        return new RealWritableFile(FileChannel.open(resolve(path), StandardOpenOption.WRITE));
    }

    @Override
    public ReadableFile openRead(String path) throws IOException {
        return new RealReadableFile(FileChannel.open(resolve(path), StandardOpenOption.READ));
    }

    @Override
    public boolean exists(String path) throws IOException {
        return Files.exists(resolve(path));
    }

    @Override
    public long size(String path) throws IOException {
        return Files.size(resolve(path));
    }

    @Override
    public List<String> list(String directory) throws IOException {
        List<String> names = new ArrayList<>();
        try (DirectoryStream<Path> entries = Files.newDirectoryStream(resolve(directory))) {
            for (Path entry : entries) {
                names.add(entry.getFileName().toString());
            }
        }
        Collections.sort(names); // the interface promises sorted names (design 5.4)
        return names;
    }

    @Override
    public void createDirectory(String directory) throws IOException {
        Files.createDirectory(resolve(directory));
    }

    @Override
    public void rename(String from, String to) throws IOException {
        try {
            Files.move(resolve(from), resolve(to), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            // Never fall back to a copy: CURRENT relies on the switch being atomic (design 6.8).
            throw new IOException("the file system cannot rename atomically: " + from + " -> " + to, e);
        }
    }

    @Override
    public void link(String existing, String newPath) throws IOException {
        Files.createLink(resolve(newPath), resolve(existing));
    }

    @Override
    public void delete(String path) throws IOException {
        Files.delete(resolve(path));
    }

    @Override
    public void syncDirectory(String directory) throws IOException {
        try (FileChannel channel = FileChannel.open(resolve(directory), StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    @Override
    public Lock lock(String path) throws IOException {
        FileChannel channel = FileChannel.open(resolve(path), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException e) {
            // Java's way of saying this same process already holds it: the contract says IOException.
            channel.close();
            throw new IOException(path + " is already locked by this process", e);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
        if (lock == null) {
            channel.close();
            throw new IOException(path + " is locked by another process");
        }
        return () -> {
            try {
                lock.release();
            } finally {
                channel.close();
            }
        };
    }

    /** The real path for a storage path: relative, {@code /}-separated, never leaving the root. */
    private Path resolve(String path) throws IOException {
        if (path.startsWith("/") || path.contains("\\")) {
            throw new IOException("storage paths are relative and use '/': " + path);
        }
        Path resolved = path.isEmpty() ? root : root.resolve(path).normalize();
        for (String part : path.split("/", -1)) {
            if (part.equals("..") || part.equals(".")) {
                throw new IOException("storage paths may not contain '.' or '..': " + path);
            }
        }
        if (!resolved.startsWith(root)) {
            throw new IOException("storage path leaves the data directory: " + path);
        }
        return resolved;
    }

    private static final class RealWritableFile implements WritableFile {

        private final FileChannel channel;

        RealWritableFile(FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public void write(byte[] data, int offset, int length) throws IOException {
            writeAt(channel.size(), data, offset, length);
        }

        @Override
        public void writeAt(long position, byte[] data, int offset, int length) throws IOException {
            ByteBuffer buffer = ByteBuffer.wrap(data, offset, length);
            while (buffer.hasRemaining()) {
                channel.write(buffer, position + buffer.position() - offset);
            }
        }

        @Override
        public void sync(boolean includeMetadata) throws IOException {
            channel.force(includeMetadata);
        }

        @Override
        public void truncate(long size) throws IOException {
            channel.truncate(size);
        }

        @Override
        public long size() throws IOException {
            return channel.size();
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }

    private static final class RealReadableFile implements ReadableFile {

        private final FileChannel channel;

        RealReadableFile(FileChannel channel) {
            this.channel = channel;
        }

        @Override
        public int read(long position, byte[] destination, int offset, int length) throws IOException {
            ByteBuffer buffer = ByteBuffer.wrap(destination, offset, length);
            long at = position;
            while (buffer.hasRemaining()) {
                int read = channel.read(buffer, at);
                if (read < 0) {
                    break; // end of file
                }
                at += read;
            }
            return buffer.position() - offset;
        }

        @Override
        public long size() throws IOException {
            return channel.size();
        }

        @Override
        public void close() throws IOException {
            channel.close();
        }
    }
}
