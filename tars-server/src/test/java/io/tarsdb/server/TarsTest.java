package io.tarsdb.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.tarsdb.common.Bytes;
import io.tarsdb.common.PlantedBugs;
import io.tarsdb.envreal.EventLoop;
import io.tarsdb.envreal.RealStorage;
import io.tarsdb.envreal.ThreadTaskRunner;
import io.tarsdb.node.CheckpointDescription;
import io.tarsdb.storage.CompactionOptions;
import io.tarsdb.storage.LsmEngine;
import io.tarsdb.storage.WriteBatch;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The engine on real files and threads, and the {@code tars} tools on what it leaves (design 11.7). */
class TarsTest {

    @TempDir
    Path data;

    private static final LsmEngine.Options SMALL = new LsmEngine.Options(
            "engine",
            64 << 10,
            16 << 10,
            1024,
            1 << 20,
            50,
            64 << 10,
            new CompactionOptions(2, 8, 12, 64 << 10, 4, 32 << 10),
            true);

    /** Opens the engine on {@link #data}, runs {@code body} on the event loop, waits for quiet, closes. */
    private interface Body {
        void run(LsmEngine engine) throws Exception;
    }

    private void withEngine(Body body) throws Exception {
        try (EventLoop loop = new EventLoop("engine-loop");
                ThreadTaskRunner runner = new ThreadTaskRunner(loop, "engine-worker")) {
            LsmEngine engine =
                    loop.call(() -> LsmEngine.open(new RealStorage(data), runner, SMALL, PlantedBugs.none()));
            loop.call(() -> {
                body.run(engine);
                return null;
            });
            // Wait until background work is done, then close on the loop.
            for (int i = 0; i < 2_000 && loop.call(engine::backgroundBusy); i++) {
                Thread.sleep(5);
            }
            loop.call(() -> {
                engine.close();
                return null;
            });
        }
    }

    private static Bytes key(int i) {
        return Bytes.ofUtf8("user" + (1000 + i % 400));
    }

    @Test
    void theEngineSurvivesARestartOnRealFilesAndVerifiesClean() throws Exception {
        CountDownLatch durable = new CountDownLatch(1);
        withEngine(engine -> {
            engine.setListener(new LsmEngine.Listener() {
                @Override
                public void onDurable(long sequence) {
                    if (sequence == 5_000) {
                        durable.countDown();
                    }
                }

                @Override
                public void onFailure(Exception error) {
                    throw new AssertionError(error);
                }
            });
            for (int i = 1; i <= 5_000; i++) {
                engine.write(WriteBatch.of(new WriteBatch.Put(key(i), Bytes.ofUtf8("value-" + i))), i);
            }
        });
        assertTrue(durable.await(30, TimeUnit.SECONDS), "writes were never acknowledged");

        withEngine(engine -> {
            assertEquals(5_000, engine.lastSequence());
            assertEquals(Optional.of(Bytes.ofUtf8("value-5000")), engine.get(key(5_000)));
            assertEquals(Optional.of(Bytes.ofUtf8("value-4601")), engine.get(key(4_601)));
            assertTrue(engine.stats().compactions() + engine.filesPerLevel().get(1) > 0 || engine.liveTables() > 0);
        });

        Output verify = tars("verify", data.toString());
        assertEquals(0, verify.status(), verify.text());
        assertTrue(verify.text().contains("no damage found"), verify.text());

        Path table = sstables().getFirst();
        Output dump = tars("dump-sst", table.toString());
        assertEquals(0, dump.status(), dump.text());
        assertTrue(dump.text().contains("@") && dump.text().contains("PUT = value-"), dump.text());

        Output log = tars("dump-log", data.resolve("engine").toString());
        assertEquals(0, log.status(), log.text());
        assertTrue(log.text().contains(".wal:"), log.text());
    }

    @Test
    void verifyReportsADamagedTable() throws Exception {
        withEngine(engine -> {
            for (int i = 1; i <= 3_000; i++) {
                engine.write(WriteBatch.of(new WriteBatch.Put(key(i), Bytes.ofUtf8("value-" + i))), i);
            }
        });
        Path table = sstables().getFirst();
        try (RandomAccessFile file = new RandomAccessFile(table.toFile(), "rw")) {
            file.seek(10);
            int b = file.read();
            file.seek(10);
            file.write(b ^ 0x10);
        }
        Output verify = tars("verify", data.toString());
        assertEquals(1, verify.status(), verify.text());
        assertTrue(verify.text().contains("DAMAGED " + table.getFileName()), verify.text());
    }

    @Test
    void verifyChecksACheckpointAgainstItsDescription() throws Exception {
        // design 10.3: a checkpoint is hard links to the engine's SSTables, its own manifest, and a description
        withEngine(engine -> {
            for (int i = 1; i <= 3_000; i++) {
                engine.write(WriteBatch.of(new WriteBatch.Put(key(i), Bytes.ofUtf8("value-" + i))), i);
            }
        });
        Files.createDirectories(data.resolve("checkpoints"));
        CountDownLatch taken = new CountDownLatch(1);
        withEngine(engine -> {
            engine.flush();
        });
        withEngine(engine -> engine.checkpoint("checkpoints/1", outcome -> {
            try {
                LsmEngine.Checkpoint c =
                        ((io.tarsdb.env.TaskRunner.Outcome.Success<LsmEngine.Checkpoint>) outcome).value();
                RealStorage storage = new RealStorage(data);
                CheckpointDescription.describe(storage, c.directory(), c.sequence(), 1, c.files())
                        .write(storage, c.directory());
                taken.countDown();
            } catch (IOException e) {
                throw new AssertionError(e);
            }
        }));
        assertTrue(taken.await(30, TimeUnit.SECONDS), "no checkpoint");
        Output clean = tars("verify", data.toString());
        assertEquals(0, clean.status(), clean.text());
        assertTrue(clean.text().contains("ok      checkpoints/1: checkpoint at index 3000"), clean.text());

        Path linked;
        try (Stream<Path> files = Files.list(data.resolve("checkpoints/1"))) {
            linked = files.filter(p -> p.toString().endsWith(".sst"))
                    .sorted()
                    .toList()
                    .getLast();
        }
        Files.delete(linked); // the engine's own link to the same file stays
        Output damaged = tars("verify", data.toString());
        assertEquals(1, damaged.status(), damaged.text());
        assertTrue(damaged.text().contains("DAMAGED checkpoints/1"), damaged.text());
    }

    @Test
    void aBadCommandPrintsUsage() {
        Output output = tars("frobnicate");
        assertEquals(2, output.status());
        assertTrue(output.text().contains("usage:"), output.text());
    }

    private List<Path> sstables() throws IOException {
        try (Stream<Path> files = Files.list(data.resolve("engine"))) {
            return files.filter(p -> p.toString().endsWith(".sst")).sorted().toList();
        }
    }

    private record Output(int status, String text) {}

    private static Output tars(String... args) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        PrintStream stream = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        int status = Tars.run(List.of(args), stream, stream);
        return new Output(status, bytes.toString(StandardCharsets.UTF_8));
    }
}
