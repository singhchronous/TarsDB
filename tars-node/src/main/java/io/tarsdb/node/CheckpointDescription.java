package io.tarsdb.node;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.Crc32c;
import io.tarsdb.common.DecodeException;
import io.tarsdb.env.Storage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The small manifest that describes a checkpoint (design 10.3, step 4): the log index and term it stands
 * for, and every file in it with its size and CRC32C. It is written last into the checkpoint directory as
 * {@value #FILE_NAME}, and sent first, so a follower knows what to expect and can check every file it
 * received before installing them (design 10.4, step 4; ADR 0048, ADR 0051).
 *
 * <pre>
 *   magic "TARSCKPT", version 1 (1 byte)
 *   index (8 bytes), term (8 bytes), file count (varint)
 *   per file: name (length-prefixed UTF-8), size (varint), CRC32C (4 bytes)
 *   CRC32C of everything before it (4 bytes)
 * </pre>
 *
 * @param index the last log index whose effects the files hold
 * @param term the term of the entry at {@code index}
 * @param files the engine's files, in the order they are sent
 */
public record CheckpointDescription(long index, long term, List<FileInfo> files) {

    /** The description's own file name, in a checkpoint directory and in a snapshot transfer. */
    public static final String FILE_NAME = "CHECKPOINT";

    private static final byte[] MAGIC = "TARSCKPT".getBytes(StandardCharsets.US_ASCII);
    private static final int VERSION = 1;
    private static final int MAX_BYTES = 1 << 20;

    /** One file of a checkpoint. */
    public record FileInfo(String name, long size, int crc) {}

    public CheckpointDescription {
        files = List.copyOf(files);
        if (index < 1 || term < 1) {
            throw new IllegalArgumentException("a checkpoint stands for a real entry: " + index + "/" + term);
        }
    }

    /** The bytes of all files together, the description not counted. */
    public long totalBytes() {
        long total = 0;
        for (FileInfo file : files) {
            total += file.size();
        }
        return total;
    }

    public byte[] encode() {
        ByteWriter out = new ByteWriter(64 + 32 * files.size());
        out.writeBytes(MAGIC).writeByte(VERSION);
        out.writeFixed64(index).writeFixed64(term).writeVarInt(files.size());
        for (FileInfo file : files) {
            out.writeLengthPrefixed(Bytes.ofUtf8(file.name()))
                    .writeVarLong(file.size())
                    .writeFixed32(file.crc());
        }
        byte[] body = out.toByteArray();
        out.writeFixed32(Crc32c.of(body));
        return out.toByteArray();
    }

    /**
     * @throws CorruptionException if the bytes are not a whole, undamaged description
     */
    public static CheckpointDescription decode(byte[] bytes) {
        if (bytes.length < MAGIC.length + 4 || bytes.length > MAX_BYTES) {
            throw new CorruptionException("checkpoint description of " + bytes.length + " bytes");
        }
        int bodyLength = bytes.length - 4;
        int stored = new ByteReader(bytes, bodyLength, 4).readFixed32();
        if (stored != Crc32c.of(bytes, 0, bodyLength)) {
            throw new CorruptionException("checkpoint description: checksum mismatch");
        }
        try {
            ByteReader in = new ByteReader(bytes, 0, bodyLength);
            for (byte b : MAGIC) {
                if (in.readByte() != (b & 0xFF)) {
                    throw new CorruptionException("not a checkpoint description");
                }
            }
            if (in.readByte() != VERSION) {
                throw new CorruptionException("unknown checkpoint description version");
            }
            long index = in.readFixed64();
            long term = in.readFixed64();
            int count = in.readVarInt();
            if (count < 0 || count > in.remaining()) {
                throw new CorruptionException("checkpoint description: bad file count " + count);
            }
            List<FileInfo> files = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                String name = in.readLengthPrefixed().asUtf8();
                files.add(new FileInfo(name, in.readVarLong(), in.readFixed32()));
            }
            if (!in.isAtEnd()) {
                throw new CorruptionException("checkpoint description: bytes after the last file");
            }
            return new CheckpointDescription(index, term, files);
        } catch (DecodeException | IllegalArgumentException e) {
            throw new CorruptionException("checkpoint description: " + e.getMessage(), e);
        }
    }

    /**
     * Reads every file of an engine checkpoint and describes it: step 4 of design 10.3, done in the background
     * because it reads every byte.
     *
     * @param files the checkpoint's files in {@code directory}, in sending order
     */
    public static CheckpointDescription describe(
            Storage storage, String directory, long index, long term, List<String> files) throws IOException {
        List<FileInfo> infos = new ArrayList<>();
        for (String name : files) {
            byte[] data = readAll(storage, directory + "/" + name);
            infos.add(new FileInfo(name, data.length, Crc32c.of(data)));
        }
        return new CheckpointDescription(index, term, infos);
    }

    /** Writes the description into {@code directory} and flushes it and the directory. */
    public void write(Storage storage, String directory) throws IOException {
        try (Storage.WritableFile file = storage.create(directory + "/" + FILE_NAME)) {
            file.write(encode());
            file.sync(true);
        }
        storage.syncDirectory(directory);
    }

    /** Reads the description in {@code directory}. */
    public static CheckpointDescription read(Storage storage, String directory) throws IOException {
        return decode(readAll(storage, directory + "/" + FILE_NAME));
    }

    /**
     * Reads the description in {@code directory} and checks that every file it names is there, with the
     * right size and checksum, and that nothing else is (design 10.4, step 4).
     *
     * @throws CorruptionException if anything is missing, extra or damaged
     */
    public static CheckpointDescription verify(Storage storage, String directory) throws IOException {
        CheckpointDescription description = read(storage, directory);
        List<String> expected = new ArrayList<>();
        expected.add(FILE_NAME);
        for (FileInfo file : description.files()) {
            String path = directory + "/" + file.name();
            if (!storage.exists(path)) {
                throw new CorruptionException("checkpoint file " + path + " is missing");
            }
            byte[] data = readAll(storage, path);
            if (data.length != file.size() || Crc32c.of(data) != file.crc()) {
                throw new CorruptionException("checkpoint file " + path + " is damaged: " + data.length + " bytes, "
                        + file.size() + " expected");
            }
            expected.add(file.name());
        }
        for (String name : storage.list(directory)) {
            if (!expected.contains(name)) {
                throw new CorruptionException("checkpoint directory " + directory + " holds an unknown file " + name);
            }
        }
        return description;
    }

    static byte[] readAll(Storage storage, String path) throws IOException {
        try (Storage.ReadableFile file = storage.openRead(path)) {
            long size = file.size();
            if (size > Integer.MAX_VALUE - 16) {
                throw new IOException(path + " is too large to read whole: " + size + " bytes");
            }
            byte[] data = new byte[(int) size];
            int done = 0;
            while (done < data.length) {
                int read = file.read(done, data, done, data.length - done);
                if (read <= 0) {
                    throw new IOException(path + ": short read at byte " + done);
                }
                done += read;
            }
            return data;
        }
    }
}
