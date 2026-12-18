package io.tarsdb.node;

import io.tarsdb.common.CorruptionException;
import io.tarsdb.env.Storage;
import io.tarsdb.raft.Message.InstallSnapshot;
import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * A follower's side of a snapshot transfer (design 10.4, steps 3 and 4). Runs on the event loop.
 *
 * <p>Chunks are written into {@value #DIRECTORY}, in the order the leader sends them: the description first,
 * then the files it lists. A chunk that does not continue exactly where the stored bytes end is ignored, and
 * the answer tells the leader where to resume. A chunk of a different snapshot (another leader, term or index)
 * throws away what was stored and starts again. After the last chunk every file is checked against the
 * description and flushed, with the directory; only then is the snapshot complete.
 *
 * <p>What was received lives only as long as the process: a restarted node deletes the directory, and the
 * leader starts the transfer over (ADR 0048). The directory exists only while a snapshot is being received.
 */
final class SnapshotReceiver {

    /** design 11.3: the snapshot being received. */
    static final String DIRECTORY = "incoming";

    /** Which snapshot is being received: chunks of another one start the transfer over. */
    record Source(int leader, long term, long index, long lastTerm) {}

    /** The answer to a chunk: how much of the stream is stored, and whether the snapshot is complete. */
    record Progress(long stored, Optional<CheckpointDescription> complete) {}

    private final Storage storage;
    private Optional<Source> source = Optional.empty();
    private Optional<CheckpointDescription> description = Optional.empty();
    private String currentFile = ""; // empty before the first chunk
    private long currentBytes; // stored bytes of currentFile
    private long finishedBytes; // stored bytes of the files before it
    private Optional<Storage.WritableFile> open = Optional.empty();

    SnapshotReceiver(Storage storage) {
        this.storage = storage;
    }

    Optional<Source> source() {
        return source;
    }

    /** Stores a chunk if it continues the stream, and says how far the stream is stored. */
    Progress accept(int from, InstallSnapshot chunk) throws IOException {
        Source from0 = new Source(from, chunk.term(), chunk.lastIncludedIndex(), chunk.lastIncludedTerm());
        if (source.isEmpty() || !source.get().equals(from0)) {
            reset();
            source = Optional.of(from0);
        }
        if (!continues(chunk)) {
            return progress();
        }
        if (!chunk.file().equals(currentFile)) {
            finishFile();
            currentFile = chunk.file();
            currentBytes = 0;
            open = Optional.of(storage.create(DIRECTORY + "/" + chunk.file()));
        }
        byte[] data = chunk.data().toByteArray();
        open.orElseThrow().write(data);
        currentBytes += data.length;
        if (!chunk.done()) {
            return progress();
        }
        finishFile();
        storage.syncDirectory(DIRECTORY);
        try {
            CheckpointDescription verified = CheckpointDescription.verify(storage, DIRECTORY);
            if (verified.index() != chunk.lastIncludedIndex() || verified.term() != chunk.lastIncludedTerm()) {
                throw new CorruptionException("the snapshot describes " + verified.index() + "/" + verified.term()
                        + ", not " + chunk.lastIncludedIndex() + "/" + chunk.lastIncludedTerm());
            }
            return new Progress(finishedBytes, Optional.of(verified));
        } catch (CorruptionException e) {
            reset(); // damaged on the way or on this disk: start over
            source = Optional.of(from0);
            return progress();
        }
    }

    /**
     * True if {@code chunk} is the next piece of the stream: the next bytes of the current file, or the start
     * of the file after it, as the description lists them.
     */
    private boolean continues(InstallSnapshot chunk) throws IOException {
        if (currentFile.isEmpty()) {
            return chunk.file().equals(CheckpointDescription.FILE_NAME) && chunk.offset() == 0;
        }
        if (chunk.file().equals(currentFile)) {
            return chunk.offset() == currentBytes;
        }
        if (chunk.offset() != 0) {
            return false;
        }
        if (currentFile.equals(CheckpointDescription.FILE_NAME)) {
            // The description is complete once the first file starts; read it to know what follows.
            open.orElseThrow().sync(true);
            try {
                description = Optional.of(CheckpointDescription.read(storage, DIRECTORY));
            } catch (CorruptionException e) {
                return false;
            }
            List<CheckpointDescription.FileInfo> files = description.get().files();
            return !files.isEmpty() && files.getFirst().name().equals(chunk.file());
        }
        List<CheckpointDescription.FileInfo> files = description.orElseThrow().files();
        for (int i = 0; i < files.size() - 1; i++) {
            if (files.get(i).name().equals(currentFile)) {
                return files.get(i).size() == currentBytes
                        && files.get(i + 1).name().equals(chunk.file());
            }
        }
        return false;
    }

    private void finishFile() throws IOException {
        if (open.isPresent()) {
            open.get().sync(true);
            open.get().close();
            open = Optional.empty();
            finishedBytes += currentBytes;
            currentBytes = 0;
        }
    }

    private Progress progress() {
        return new Progress(finishedBytes + currentBytes, Optional.empty());
    }

    /** Throws away what was received, and the directory with it. */
    void reset() throws IOException {
        if (open.isPresent()) {
            open.get().close();
            open = Optional.empty();
        }
        source = Optional.empty();
        description = Optional.empty();
        currentFile = "";
        currentBytes = 0;
        finishedBytes = 0;
        SnapshotInstall.deleteTree(storage, DIRECTORY);
        storage.createDirectory(DIRECTORY);
    }

    /**
     * The directory was installed (renamed away). Start empty; the next snapshot's first chunk creates a new
     * directory.
     */
    void installed() {
        open = Optional.empty();
        source = Optional.empty();
        description = Optional.empty();
        currentFile = "";
        currentBytes = 0;
        finishedBytes = 0;
    }
}
