package io.tarsdb.env;

import java.io.IOException;
import java.util.List;

/**
 * Files and directories, with explicit control over durability (design 4.1, 5.2, 12.4).
 *
 * <p><b>The durability contract.</b> This interface follows POSIX semantics on Linux, and the simulated
 * disk implements exactly these rules. Code that is correct against them survives a crash at any instant.
 *
 * <ol>
 *   <li>{@link WritableFile#write} returning means nothing about durability. The bytes sit in memory (the
 *       operating system's page cache). A crash may lose them, or keep only a prefix of them: a <em>torn
 *       write</em> that can stop mid-record.
 *   <li>{@link WritableFile#sync} returning means that file's <em>contents</em> are on stable storage.
 *   <li>A file's <em>name</em> lives in its directory. Creating, renaming, deleting or hard-linking a file
 *       changes the directory, and that change is durable only after {@link #syncDirectory} on that
 *       directory. Without it, a fully synced file can vanish after a crash.
 *   <li>{@link #rename} is atomic: after a crash, the target name refers to either the old file or the new
 *       one, never a mix. This is how {@code CURRENT} switches manifests (design 6.8).
 * </ol>
 *
 * <p>The order that follows from these rules is the crash-safety ordering rule of design 6.9: write the new
 * file, sync it, sync its directory, record it in the manifest and sync that, and only then delete old files.
 *
 * <p><b>Paths</b> are relative to the node's data directory and use {@code /} as the separator, for example
 * {@code "engine/000012.sst"}. They never start with {@code /} and never contain {@code ..}. The data
 * directory itself is the empty path {@code ""}, so {@code syncDirectory("")} makes a new top-level
 * directory such as {@code engine} durable.
 *
 * <p><b>Errors.</b> Every operation may throw {@link IOException}. A failed sync is fatal: the node must
 * stop, not retry, because Linux may already have discarded the unwritten data and a second sync could
 * falsely succeed (design 7.7).
 */
public interface Storage {

    /**
     * Creates a new, empty file and opens it for writing: appending, or at a position with {@link
     * WritableFile#writeAt}.
     *
     * @throws IOException if the file already exists or its directory does not
     */
    WritableFile create(String path) throws IOException;

    /**
     * Opens an existing file for appending at its end. Used to keep writing the last Raft log segment after
     * a restart.
     */
    WritableFile openAppend(String path) throws IOException;

    /** Opens an existing file for reading at any position. */
    ReadableFile openRead(String path) throws IOException;

    /** True if a file or directory exists at {@code path}. */
    boolean exists(String path) throws IOException;

    /** The size in bytes of the file at {@code path}. */
    long size(String path) throws IOException;

    /**
     * Names of the entries directly inside {@code directory}, sorted, so every implementation returns them
     * in the same order (design 5.4).
     */
    List<String> list(String directory) throws IOException;

    /** Creates {@code directory}. Its parent must exist. Durable after {@link #syncDirectory} on the parent. */
    void createDirectory(String directory) throws IOException;

    /**
     * Atomically renames the file {@code from} to {@code to}, replacing {@code to} if it exists; or renames
     * the directory {@code from}, in which case {@code to} must not exist. Durable after {@link #syncDirectory}
     * on the directory (or both directories) involved. Installing a snapshot renames engine directories
     * (design 10.5).
     */
    void rename(String from, String to) throws IOException;

    /**
     * Creates {@code newPath} as a second name for the contents of {@code existing} (a hard link). No data is
     * copied, and the contents survive even if {@code existing} is later deleted. Snapshots use this to
     * freeze a set of SSTables at no cost (design 10.3).
     */
    void link(String existing, String newPath) throws IOException;

    /** Deletes a file, or an empty directory. Durable after {@link #syncDirectory} on its parent. */
    void delete(String path) throws IOException;

    /** Makes every pending create, rename, link and delete inside {@code directory} durable. */
    void syncDirectory(String directory) throws IOException;

    /**
     * Takes an exclusive lock on {@code path} (creating it if needed), so two processes never open the same
     * data directory (the {@code LOCK} file of design 6.12 and 11.3).
     *
     * @throws IOException if another process holds the lock
     */
    Lock lock(String path) throws IOException;

    /** A held lock on a data directory. Closing it releases the lock. */
    interface Lock extends AutoCloseable {
        @Override
        void close() throws IOException;
    }

    /** A file open for appending. */
    interface WritableFile extends AutoCloseable {

        /** Appends {@code length} bytes of {@code data} from {@code offset}. Not durable until {@link #sync}. */
        void write(byte[] data, int offset, int length) throws IOException;

        /** Appends all of {@code data}. */
        default void write(byte[] data) throws IOException {
            write(data, 0, data.length);
        }

        /**
         * Writes {@code length} bytes of {@code data} from {@code offset} at byte {@code position} of the file,
         * over what is there and growing the file if they reach past its end. Not durable until {@link #sync}.
         * The log writes records over zeros it wrote earlier, so a flush need not record a new file length
         * (ADR 0060).
         */
        void writeAt(long position, byte[] data, int offset, int length) throws IOException;

        /**
         * Waits until everything written so far is on stable storage: Java's {@code FileChannel.force}, the
         * equivalent of {@code fsync}.
         *
         * @param includeMetadata {@code false} flushes the data and, when it changed, the file length, which
         *     is all an append needs ({@code fdatasync} on Linux). {@code true} also flushes other metadata
         *     such as timestamps; used when a file is first created (design 7.6).
         * @throws IOException on failure, which is fatal to the node (design 7.7)
         */
        void sync(boolean includeMetadata) throws IOException;

        /**
         * Shrinks the file to {@code size} bytes. Used to cut a torn record off the end of the last Raft log
         * segment (design 7.8). Durable after {@link #sync}.
         */
        void truncate(long size) throws IOException;

        /** Current size in bytes, including bytes not yet synced. */
        long size() throws IOException;

        /** Closes the file. Does <em>not</em> sync it. */
        @Override
        void close() throws IOException;
    }

    /** A file open for reading. */
    interface ReadableFile extends AutoCloseable {

        /**
         * Reads up to {@code length} bytes starting at {@code position} into {@code destination}.
         *
         * @return the number of bytes read, which is less than {@code length} only at the end of the file
         */
        int read(long position, byte[] destination, int offset, int length) throws IOException;

        /** Current size in bytes. */
        long size() throws IOException;

        @Override
        void close() throws IOException;
    }
}
