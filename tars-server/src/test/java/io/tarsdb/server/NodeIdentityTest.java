package io.tarsdb.server;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.CorruptionException;
import io.tarsdb.envreal.RealStorage;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** design 11.4, step 1: a data directory belongs to one node of one cluster. */
class NodeIdentityTest {

    @TempDir
    Path data;

    @Test
    void theFirstStartClaimsTheDirectoryAndLaterStartsCheckIt() throws Exception {
        RealStorage storage = new RealStorage(data);
        NodeIdentity.claimOrCheck(storage, 1, 0xabcL);
        assertDoesNotThrow(() -> NodeIdentity.claimOrCheck(storage, 1, 0xabcL));
        NodeIdentity.MismatchException otherNode =
                assertThrows(NodeIdentity.MismatchException.class, () -> NodeIdentity.claimOrCheck(storage, 2, 0xabcL));
        assertTrue(otherNode.getMessage().contains("belongs to node 1 of cluster abc"), otherNode.getMessage());
        assertThrows(NodeIdentity.MismatchException.class, () -> NodeIdentity.claimOrCheck(storage, 1, 0xdefL));
    }

    @Test
    void aDamagedIdentityStopsTheNode() throws Exception {
        RealStorage storage = new RealStorage(data);
        NodeIdentity.claimOrCheck(storage, 3, 42);
        try (RandomAccessFile file =
                new RandomAccessFile(data.resolve(NodeIdentity.FILE).toFile(), "rw")) {
            file.seek(9); // the node id
            file.write(7);
        }
        assertThrows(CorruptionException.class, () -> NodeIdentity.claimOrCheck(storage, 3, 42));
    }
}
