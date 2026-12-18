package io.tarsdb.node;

import io.tarsdb.common.Bytes;
import io.tarsdb.env.Storage;
import io.tarsdb.raft.Message.InstallSnapshot;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * A leader's transfer of one checkpoint to one follower (design 10.4). Runs on the event loop.
 *
 * <p>The checkpoint is sent as one stream: the description ({@link CheckpointDescription#FILE_NAME}) first,
 * then each file in the description's order, in chunks of at most {@code chunkBytes}, one chunk in flight at
 * a time. The follower answers each chunk with how many bytes of the stream it has stored, and the next chunk
 * starts there. A lost chunk or answer is sent again after a heartbeat interval with no answer; a follower that
 * restarted and lost what it had answers 0, and the transfer starts over (ADR 0048).
 */
final class SnapshotSender {

    /** A leader's checkpoint, ready to send: its directory and its description. */
    record Checkpoint(String directory, CheckpointDescription description, byte[] descriptionBytes) {}

    private record Part(String name, long start, long size) {}

    final int peer;
    final long term;
    final Checkpoint checkpoint;
    private final List<Part> parts = new ArrayList<>();
    private final long total;
    private long acked; // the follower has stored the stream up to here
    private int ticksSinceSend;

    SnapshotSender(int peer, long term, Checkpoint checkpoint) {
        this.peer = peer;
        this.term = term;
        this.checkpoint = checkpoint;
        long start = 0;
        parts.add(new Part(CheckpointDescription.FILE_NAME, 0, checkpoint.descriptionBytes().length));
        start += checkpoint.descriptionBytes().length;
        for (CheckpointDescription.FileInfo file : checkpoint.description().files()) {
            parts.add(new Part(file.name(), start, file.size()));
            start += file.size();
        }
        this.total = start;
    }

    long index() {
        return checkpoint.description().index();
    }

    /** The follower says it has stored {@code stored} bytes; returns false if that makes no sense. */
    boolean acknowledged(long stored) {
        if (stored < 0 || stored > total) {
            return false;
        }
        acked = stored;
        return true;
    }

    long acked() {
        return acked;
    }

    /** Counts a tick; true once a heartbeat interval has passed with no answer, so the chunk is sent again. */
    boolean tickIsOverdue(int heartbeatTicks) {
        ticksSinceSend++;
        return ticksSinceSend >= heartbeatTicks;
    }

    /** The chunk that starts at {@link #acked()}. */
    InstallSnapshot nextChunk(Storage storage, int leaderId, int chunkBytes) throws IOException {
        ticksSinceSend = 0;
        long position = Math.min(acked, total - 1);
        Part part = parts.getLast();
        for (Part p : parts) {
            if (position < p.start() + p.size()) {
                part = p;
                break;
            }
        }
        long offset = position - part.start();
        int length = (int) Math.min(chunkBytes, part.size() - offset);
        byte[] data = new byte[length];
        if (part.name().equals(CheckpointDescription.FILE_NAME)) {
            System.arraycopy(checkpoint.descriptionBytes(), (int) offset, data, 0, length);
        } else {
            try (Storage.ReadableFile file = storage.openRead(checkpoint.directory() + "/" + part.name())) {
                int done = 0;
                while (done < length) {
                    int read = file.read(offset + done, data, done, length - done);
                    if (read <= 0) {
                        throw new IOException("short read of " + part.name() + " at " + (offset + done));
                    }
                    done += read;
                }
            }
        }
        boolean done = part.start() + offset + length == total;
        CheckpointDescription description = checkpoint.description();
        return new InstallSnapshot(
                term,
                leaderId,
                description.index(),
                description.term(),
                part.name(),
                offset,
                Bytes.ofOwned(data),
                done);
    }
}
