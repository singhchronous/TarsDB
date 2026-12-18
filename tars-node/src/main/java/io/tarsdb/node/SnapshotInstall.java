package io.tarsdb.node;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.DecodeException;
import io.tarsdb.env.Storage;
import io.tarsdb.log.LogRecord;
import io.tarsdb.log.RecordFile;
import java.io.IOException;
import java.util.List;
import java.util.Optional;

/**
 * Installing a received snapshot atomically, and finishing an install a crash interrupted (design 10.5,
 * 11.4).
 *
 * <p>The steps, each flushed before the next:
 *
 * <ol>
 *   <li>Write the install-intent record {@value #INTENT}: the snapshot's index and term.
 *   <li>Close the engine; rename its directory to {@value #OLD}; rename {@link SnapshotReceiver#DIRECTORY}
 *       to the engine's directory; flush the data directory.
 *   <li>Reset the Raft log with a SNAPSHOT_MARK (the node does this through the Raft core).
 *   <li>Once the mark is durable, delete {@value #OLD} and then the intent record.
 * </ol>
 *
 * <p>A crash anywhere leaves either no intent record, and the old engine untouched, or an intent record, and
 * startup finishes the renames and the log reset ({@link #recover}). So the node never runs on half an
 * install. Planted bug B14 skips the intent record (design 13.5). The names, the rename of the intent, and
 * deleting the old engine only once the mark is durable are ADR 0051.
 */
final class SnapshotInstall {

    /** The install-intent record (design 10.5, step 1). */
    static final String INTENT = "INSTALL";

    /** The intent record while it is written; renamed to {@link #INTENT} once flushed. */
    static final String INTENT_DRAFT = "INSTALL.tmp";

    /** Where the old engine directory goes while the new one takes its place. */
    static final String OLD = "engine.old";

    private static final int INTENT_RECORD = 1;

    /** What the intent record says: the snapshot's index and term. */
    record Intent(long index, long term) {}

    private SnapshotInstall() {}

    /**
     * Step 1: writes the intent record and flushes it, with its name. It is written under another name and
     * renamed into place, so {@value #INTENT} never exists half-written: a crash before the rename leaves no
     * intent, and the install never started (docs/bugs/0003).
     */
    static void writeIntent(Storage storage, Intent intent) throws IOException {
        if (storage.exists(INTENT_DRAFT)) {
            storage.delete(INTENT_DRAFT);
        }
        try (RecordFile.Writer file = RecordFile.create(storage, INTENT_DRAFT, 1)) {
            ByteWriter out = new ByteWriter(16);
            out.writeFixed64(intent.index()).writeFixed64(intent.term());
            file.append(new LogRecord(INTENT_RECORD, out.toBytes()));
            file.sync();
        }
        storage.rename(INTENT_DRAFT, INTENT);
        storage.syncDirectory("");
    }

    /** Step 2, after the engine is closed: the new engine directory takes the old one's place. */
    static void swap(Storage storage, String engineDirectory) throws IOException {
        storage.rename(engineDirectory, OLD);
        storage.rename(SnapshotReceiver.DIRECTORY, engineDirectory);
        storage.syncDirectory("");
    }

    /** Step 4, once the log's SNAPSHOT_MARK is durable: the old engine and the intent record go. */
    static void finish(Storage storage) throws IOException {
        deleteTree(storage, OLD);
        storage.syncDirectory("");
        if (storage.exists(INTENT)) {
            storage.delete(INTENT);
            storage.syncDirectory("");
        }
    }

    /**
     * design 11.4, step 2: at startup, before the engine opens, completes an install a crash interrupted. With
     * no intent record, any half-received snapshot and any old engine directory are thrown away.
     *
     * @return the snapshot whose install is under way, if any: the node must still make sure its log starts
     *     after it, and then call {@link #finish}
     */
    static Optional<Intent> recover(Storage storage, String engineDirectory) throws IOException {
        boolean changed = deleteTree(storage, INTENT_DRAFT); // never renamed: the install never started
        Optional<Intent> intent = readIntent(storage);
        if (intent.isEmpty()) {
            changed |= deleteTree(storage, SnapshotReceiver.DIRECTORY);
            changed |= deleteTree(storage, OLD);
            if (changed) {
                storage.syncDirectory("");
            }
            return intent;
        }
        boolean incoming = storage.exists(SnapshotReceiver.DIRECTORY);
        boolean engine = storage.exists(engineDirectory);
        boolean old = storage.exists(OLD);
        if (incoming) {
            // The renames had not both survived: finish them. The received files were verified and flushed
            // before the intent was written, so they are complete. While the intent exists no new receiving
            // directory is made, so this one is the snapshot.
            if (engine && old) {
                throw new CorruptionException(
                        "an install was interrupted, but the old, the new and the live engine directories all exist");
            }
            if (engine) {
                storage.rename(engineDirectory, OLD);
            }
            storage.rename(SnapshotReceiver.DIRECTORY, engineDirectory);
            storage.syncDirectory("");
        } else if (!engine) {
            throw new CorruptionException("an install was interrupted, and neither the new nor the live engine exists");
        }
        return intent;
    }

    private static Optional<Intent> readIntent(Storage storage) throws IOException {
        if (!storage.exists(INTENT)) {
            return Optional.empty();
        }
        RecordFile.Contents contents = RecordFile.read(storage, INTENT, 1, 64);
        if (contents.records().size() != 1) {
            // it was flushed before it was renamed, so it is whole
            throw new CorruptionException(
                    "the install-intent record holds " + contents.records().size() + " records");
        }
        try {
            LogRecord record = contents.records().getFirst();
            ByteReader in = new ByteReader(record.payload().toByteArray());
            Intent intent = new Intent(in.readFixed64(), in.readFixed64());
            if (record.type() != INTENT_RECORD || !in.isAtEnd() || intent.index() < 1 || intent.term() < 1) {
                throw new CorruptionException("bad install-intent record");
            }
            return Optional.of(intent);
        } catch (DecodeException e) {
            throw new CorruptionException("bad install-intent record: " + e.getMessage(), e);
        }
    }

    /**
     * Deletes {@code path} and, if it is a directory, everything in it. The caller flushes the parent.
     *
     * @return true if anything was there
     */
    static boolean deleteTree(Storage storage, String path) throws IOException {
        if (!storage.exists(path)) {
            return false;
        }
        List<String> children;
        try {
            children = storage.list(path);
        } catch (IOException notADirectory) {
            children = List.of();
        }
        for (String child : children) {
            deleteTree(storage, path + "/" + child);
        }
        storage.delete(path);
        return true;
    }
}
