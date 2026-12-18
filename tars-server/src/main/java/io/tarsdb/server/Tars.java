package io.tarsdb.server;

import io.tarsdb.common.CorruptionException;
import io.tarsdb.envreal.RealStorage;
import io.tarsdb.log.LogDump;
import io.tarsdb.node.CheckpointDescription;
import io.tarsdb.node.RaftNode;
import io.tarsdb.storage.EngineVerifier;
import io.tarsdb.storage.TableDump;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;

/**
 * The {@code tars} command-line tool (design 11.7, ADR 0035). Milestone 3 brings the offline tools; running a node
 * ({@code tars server}) and the client commands arrive with the real runtime in milestone 8.
 *
 * <pre>
 *   tars verify &lt;data-dir&gt;           check every checksum, checkpoints included; exit 1 if anything is damaged
 *   tars dump-sst &lt;file.sst&gt;          print an SSTable's properties and entries
 *   tars dump-log &lt;dir&gt; [suffix]      print the records of every log segment (default suffix .wal)
 * </pre>
 *
 * <p>Exit status: 0 for success, 1 if damage was found, 2 for a usage error.
 */
public final class Tars {

    /** Generous enough for every record TarsDB writes; a longer length field is damage. */
    private static final int MAX_RECORD_BYTES = 64 << 20;

    private Tars() {}

    public static void main(String[] args) {
        System.exit(run(List.of(args), System.out, System.err));
    }

    /** Runs one command; returns the exit status. Separate from {@link #main} so tests can call it. */
    static int run(List<String> args, PrintStream out, PrintStream err) {
        if (args.isEmpty()) {
            return usage(err);
        }
        try {
            return switch (args.getFirst()) {
                case "verify" -> args.size() == 2 ? verify(Path.of(args.get(1)), out) : usage(err);
                case "dump-sst" -> args.size() == 2 ? dumpSst(Path.of(args.get(1)), out) : usage(err);
                case "dump-log" ->
                    args.size() == 2 || args.size() == 3
                            ? dumpLog(Path.of(args.get(1)), args.size() == 3 ? args.get(2) : ".wal", out)
                            : usage(err);
                default -> usage(err);
            };
        } catch (CorruptionException e) {
            err.println("damaged: " + e.getMessage());
            return 1;
        } catch (IOException e) {
            err.println("error: " + e.getMessage());
            return 1;
        }
    }

    private static int verify(Path dataDirectory, PrintStream out) throws IOException {
        RealStorage storage = new RealStorage(dataDirectory);
        int problems = print(EngineVerifier.verify(storage, "engine"), "", out);
        // design 10.3: each checkpoint is an engine directory of its own, with a description of every file
        if (storage.exists(RaftNode.CHECKPOINT_DIRECTORY)) {
            for (String name : storage.list(RaftNode.CHECKPOINT_DIRECTORY)) {
                String directory = RaftNode.CHECKPOINT_DIRECTORY + "/" + name;
                if (!storage.exists(directory + "/" + CheckpointDescription.FILE_NAME)) {
                    out.println("note    " + directory + ": no description yet; startup deletes it");
                    continue;
                }
                try {
                    CheckpointDescription d = CheckpointDescription.verify(storage, directory);
                    out.println("ok      " + directory + ": checkpoint at index " + d.index() + ", term " + d.term()
                            + ", " + d.files().size() + " files, " + d.totalBytes() + " bytes");
                } catch (CorruptionException e) {
                    out.println("DAMAGED " + directory + ": " + e.getMessage());
                    problems++;
                    continue;
                }
                problems += print(EngineVerifier.verify(storage, directory), directory + "/", out);
            }
        }
        // design 10.5, 11.4: what a crash during a snapshot leaves, and what startup does with it
        if (storage.exists("incoming")) {
            out.println("note    incoming: a snapshot partly received; startup deletes it");
        }
        if (storage.exists("INSTALL")) {
            out.println("note    INSTALL: a snapshot install was interrupted; startup finishes it");
        }
        out.println(problems == 0 ? "no damage found" : problems + " problems: do not start this node");
        return problems == 0 ? 0 : 1;
    }

    private static int print(EngineVerifier.Report report, String prefix, PrintStream out) {
        report.checked().forEach(line -> out.println("ok      " + prefix + line));
        report.notes().forEach(line -> out.println("note    " + prefix + line));
        report.problems().forEach(line -> out.println("DAMAGED " + prefix + line));
        return report.problems().size();
    }

    private static int dumpSst(Path file, PrintStream out) throws IOException {
        Path parent = file.toAbsolutePath().getParent();
        TableDump.dump(new RealStorage(parent), file.getFileName().toString(), out::println);
        return 0;
    }

    private static int dumpLog(Path directory, String suffix, PrintStream out) throws IOException {
        LogDump.dump(new RealStorage(directory), "", suffix, MAX_RECORD_BYTES, out::println);
        return 0;
    }

    private static int usage(PrintStream err) {
        err.println("usage:");
        err.println("  tars verify <data-dir>          check every checksum, checkpoints included; exit 1 if damaged");
        err.println("  tars dump-sst <file.sst>        print an SSTable's properties and entries");
        err.println("  tars dump-log <dir> [suffix]    print the records of every log segment (default .wal)");
        return 2;
    }
}
