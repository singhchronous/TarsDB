package io.tarsdb.server;

import io.tarsdb.common.ByteReader;
import io.tarsdb.common.ByteWriter;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.Crc32c;
import io.tarsdb.common.DecodeException;
import io.tarsdb.env.Storage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * {@code data/node.id} (design 11.3, 11.4): which node and which cluster a data directory belongs to, written
 * once at first start and checked at every start after.
 *
 * <p>It stops the two mistakes that would quietly break Raft: starting node 2 on node 1's directory (two nodes
 * would then share one vote and one log), and pointing a node of one cluster at another cluster's directory.
 *
 * <pre>
 *   magic "TARSNODE", version 1 (1 byte), node id (varint), cluster id (8 bytes), CRC32C of the rest (4 bytes)
 * </pre>
 */
final class NodeIdentity {

    static final String FILE = "node.id";
    private static final String DRAFT = "node.id.tmp";
    private static final byte[] MAGIC = "TARSNODE".getBytes(StandardCharsets.US_ASCII);
    private static final int VERSION = 1;

    private NodeIdentity() {}

    /** A directory that belongs to another node or cluster. */
    static final class MismatchException extends IOException {
        private static final long serialVersionUID = 1L;

        MismatchException(String message) {
            super(message);
        }
    }

    /**
     * Writes the identity on first start; afterwards checks it (design 11.4, step 1).
     *
     * @throws MismatchException if the directory is another node's or another cluster's
     * @throws CorruptionException if the file is damaged
     */
    static void claimOrCheck(Storage storage, int nodeId, long clusterId) throws IOException {
        if (storage.exists(DRAFT)) {
            storage.delete(DRAFT); // a first start that crashed before the rename: start it again
        }
        if (!storage.exists(FILE)) {
            write(storage, nodeId, clusterId);
            return;
        }
        long[] found = read(storage);
        if (found[0] != nodeId || found[1] != clusterId) {
            throw new MismatchException("this data directory belongs to node " + found[0] + " of cluster "
                    + Long.toHexString(found[1]) + ", not node " + nodeId + " of cluster "
                    + Long.toHexString(clusterId));
        }
    }

    private static void write(Storage storage, int nodeId, long clusterId) throws IOException {
        ByteWriter body = new ByteWriter(32).writeBytes(MAGIC).writeByte(VERSION);
        body.writeVarInt(nodeId).writeFixed64(clusterId);
        byte[] bytes = body.toByteArray();
        byte[] file = new ByteWriter(bytes.length + 4)
                .writeBytes(bytes)
                .writeFixed32(Crc32c.of(bytes))
                .toByteArray();
        // Written aside, then renamed: node.id exists only whole (as the install intent, docs/bugs/0003).
        try (Storage.WritableFile out = storage.create(DRAFT)) {
            out.write(file);
            out.sync(true);
        }
        storage.rename(DRAFT, FILE);
        storage.syncDirectory("");
    }

    /** {node id, cluster id}. */
    private static long[] read(Storage storage) throws IOException {
        byte[] file;
        try (Storage.ReadableFile in = storage.openRead(FILE)) {
            file = new byte[(int) in.size()];
            int done = 0;
            while (done < file.length) {
                int n = in.read(done, file, done, file.length - done);
                if (n < 0) {
                    break;
                }
                done += n;
            }
        }
        if (file.length < MAGIC.length + 1 + 4) {
            throw new CorruptionException(FILE + " is " + file.length + " bytes: too short");
        }
        byte[] body = Arrays.copyOf(file, file.length - 4);
        if (Crc32c.of(body) != new ByteReader(Arrays.copyOfRange(file, body.length, file.length)).readFixed32()) {
            throw new CorruptionException(FILE + ": checksum mismatch");
        }
        if (!Arrays.equals(Arrays.copyOf(body, MAGIC.length), MAGIC)) {
            throw new CorruptionException(FILE + ": not a node identity file");
        }
        ByteReader in = new ByteReader(Arrays.copyOfRange(body, MAGIC.length, body.length));
        try {
            if (in.readByte() != VERSION) {
                throw new CorruptionException(FILE + ": unknown version");
            }
            return new long[] {in.readVarInt(), in.readFixed64()};
        } catch (DecodeException e) {
            throw new CorruptionException(FILE + ": " + e.getMessage());
        }
    }
}
