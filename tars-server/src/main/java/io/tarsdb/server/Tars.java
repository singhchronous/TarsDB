package io.tarsdb.server;

import io.tarsdb.common.CorruptionException;
import io.tarsdb.envreal.RealStorage;
import io.tarsdb.log.LogDump;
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
 *   tars verify &lt;data-dir&gt;           check every checksum; exit 1 if anything is damaged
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
        EngineVerifier.Report report = EngineVerifier.verify(new RealStorage(dataDirectory), "engine");
        report.checked().forEach(line -> out.println("ok      " + line));
        report.notes().forEach(line -> out.println("note    " + line));
        report.problems().forEach(line -> out.println("DAMAGED " + line));
        out.println(report.ok() ? "no damage found" : report.problems().size() + " problems: do not start this node");
        return report.ok() ? 0 : 1;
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
        err.println("  tars verify <data-dir>          check every checksum; exit 1 if anything is damaged");
        err.println("  tars dump-sst <file.sst>        print an SSTable's properties and entries");
        err.println("  tars dump-log <dir> [suffix]    print the records of every log segment (default .wal)");
        return 2;
    }
}
