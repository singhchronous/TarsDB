package io.tarsdb.server;

import io.tarsdb.client.TarsClient;
import io.tarsdb.client.TarsClient.Outcome;
import io.tarsdb.common.Bytes;
import io.tarsdb.common.CorruptionException;
import io.tarsdb.common.protocol.Result;
import io.tarsdb.envreal.RealStorage;
import io.tarsdb.log.LogDump;
import io.tarsdb.node.CheckpointDescription;
import io.tarsdb.node.RaftNode;
import io.tarsdb.storage.EngineVerifier;
import io.tarsdb.storage.TableDump;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code tars} command-line tool (design 11.7; ADR 0035, ADR 0053).
 *
 * <pre>
 *   tars server --config node1.conf      run a node until stopped
 *   tars put k v [--config FILE]         client operations, through any node (default config: tars.conf)
 *   tars get k
 *   tars delete k
 *   tars cas k old new                   set k to new if it holds old; --absent in place of old: if k is absent
 *   tars status                          each node's role, term, commit and applied index
 *   tars verify &lt;data-dir&gt;              check every checksum, checkpoints included; exit 1 if anything is damaged
 *   tars dump-sst &lt;file.sst&gt;             print an SSTable's properties and entries
 *   tars dump-log &lt;dir&gt; [suffix]         print the records of every log segment (default suffix .wal)
 * </pre>
 *
 * <p>Arguments are parsed by hand (ADR 0053): there are few, and a library would add more to read than it saves.
 *
 * <p>Exit status: 0 for success; 1 for an error, damage found, or a node that failed; 2 for a usage error; 3
 * if a write's outcome is unknown (it may or may not have happened); 4 if a compare-and-set found another
 * value.
 */
public final class Tars {

    /** Generous enough for every record TarsDB writes; a longer length field is damage. */
    private static final int MAX_RECORD_BYTES = 64 << 20;

    private Tars() {}

    public static void main(String[] args) {
        System.exit(run(List.of(args), System.out, System.err));
    }

    /** Runs one command; returns the exit status. Separate from {@link #main} so tests can call it. */
    static int run(List<String> arguments, PrintStream out, PrintStream err) {
        List<String> args = new ArrayList<>(arguments);
        Optional<String> configOption = takeOption(args, "--config");
        boolean absent = args.remove("--absent");
        if (args.isEmpty() || configOption.isPresent() && configOption.get().isEmpty()) {
            return usage(err);
        }
        Path config = Path.of(configOption.orElse(args.getFirst().equals("server") ? "node.conf" : "tars.conf"));
        try {
            return switch (args.getFirst()) {
                case "server" -> args.size() == 1 ? server(config, err) : usage(err);
                case "put" -> args.size() == 3 ? put(config, args.get(1), args.get(2), out, err) : usage(err);
                case "get" -> args.size() == 2 ? get(config, args.get(1), out, err) : usage(err);
                case "delete" -> args.size() == 2 ? delete(config, args.get(1), out, err) : usage(err);
                case "cas" ->
                    absent && args.size() == 3
                            ? cas(config, args.get(1), Optional.empty(), args.get(2), out, err)
                            : !absent && args.size() == 4
                                    ? cas(config, args.get(1), Optional.of(args.get(2)), args.get(3), out, err)
                                    : usage(err);
                case "status" -> args.size() == 1 ? status(config, out, err) : usage(err);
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
        } catch (ServerConfig.ConfigException e) {
            err.println("configuration " + config + ": " + e.getMessage());
            return 2;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 1;
        }
    }

    /** Removes {@code name value} from the arguments; empty string if the value is missing. */
    private static Optional<String> takeOption(List<String> args, String name) {
        int at = args.indexOf(name);
        if (at < 0) {
            return Optional.empty();
        }
        args.remove(at);
        return Optional.of(at < args.size() ? args.remove(at) : "");
    }

    // ---- Running a node (design 11.4, 11.5) ----

    private static int server(Path configFile, PrintStream err)
            throws IOException, ServerConfig.ConfigException, InterruptedException {
        ServerConfig config = ServerConfig.read(configFile);
        Server server = Server.start(config);
        // SIGTERM, for example from `docker stop`: the polite stop. kill -9 skips it, and recovery copes.
        Runtime.getRuntime().addShutdownHook(Thread.ofPlatform().unstarted(server::close));
        boolean failed = server.awaitStop();
        if (failed) {
            server.close();
            err.println("the node stopped after a failure; see the log");
            return 1;
        }
        return 0;
    }

    // ---- Client commands ----

    private static int put(Path config, String key, String value, PrintStream out, PrintStream err)
            throws IOException, ServerConfig.ConfigException {
        try (RealClient client = client(config)) {
            return report(client.put(Bytes.ofUtf8(key), Bytes.ofUtf8(value)), out, err);
        }
    }

    private static int get(Path config, String key, PrintStream out, PrintStream err)
            throws IOException, ServerConfig.ConfigException {
        try (RealClient client = client(config)) {
            return report(client.get(Bytes.ofUtf8(key)), out, err);
        }
    }

    private static int delete(Path config, String key, PrintStream out, PrintStream err)
            throws IOException, ServerConfig.ConfigException {
        try (RealClient client = client(config)) {
            return report(client.delete(Bytes.ofUtf8(key)), out, err);
        }
    }

    private static int cas(
            Path config, String key, Optional<String> expected, String value, PrintStream out, PrintStream err)
            throws IOException, ServerConfig.ConfigException {
        try (RealClient client = client(config)) {
            return report(
                    client.compareAndSet(Bytes.ofUtf8(key), expected.map(Bytes::ofUtf8), Bytes.ofUtf8(value)),
                    out,
                    err);
        }
    }

    private static RealClient client(Path config) throws IOException, ServerConfig.ConfigException {
        return new RealClient(ClientConfig.read(config), TarsClient.Options.defaults());
    }

    private static int report(Outcome outcome, PrintStream out, PrintStream err) {
        return switch (outcome) {
            case Outcome.Indeterminate _ -> {
                err.println("no answer before the deadline: the write may or may not have happened");
                yield 3;
            }
            case Outcome.Done(Result.Ok ok) -> {
                out.println(ok.value().map(Bytes::asUtf8).orElse("ok"));
                yield 0;
            }
            case Outcome.Done(Result.NotFound _) -> {
                out.println("(not found)");
                yield 0;
            }
            case Outcome.Done(Result.CasFailed failed) -> {
                out.println("not set: the key holds "
                        + failed.current().map(v -> "\"" + v.asUtf8() + "\"").orElse("nothing"));
                yield 4;
            }
            case Outcome.Done done -> {
                err.println("refused: " + done.result());
                yield 1;
            }
        };
    }

    // ---- Status (design 16.3) ----

    private static final Pattern FIELD = Pattern.compile("\"(\\w+)\":(\"[^\"]*\"|[^,}]+)");

    private static int status(Path configFile, PrintStream out, PrintStream err)
            throws IOException, ServerConfig.ConfigException, InterruptedException {
        ClientConfig config = ClientConfig.read(configFile);
        HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
        out.printf(
                "%-5s %-10s %-6s %-7s %-10s %-10s %-10s%n",
                "node", "role", "term", "leader", "commit", "applied", "last");
        int down = 0;
        for (Map.Entry<Integer, InetSocketAddress> node : config.status().entrySet()) {
            InetSocketAddress a = node.getValue();
            URI uri = URI.create("http://" + a.getHostString() + ":" + a.getPort() + "/status");
            try {
                HttpResponse<String> response = http.send(
                        HttpRequest.newBuilder(uri)
                                .timeout(Duration.ofSeconds(2))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                Map<String, String> f = fields(response.body());
                out.printf(
                        "%-5d %-10s %-6s %-7s %-10s %-10s %-10s%s%n",
                        node.getKey(),
                        f.getOrDefault("role", "?"),
                        f.getOrDefault("term", "?"),
                        f.getOrDefault("leader", "?").replace("null", "-"),
                        f.getOrDefault("commitIndex", "?"),
                        f.getOrDefault("appliedIndex", "?"),
                        f.getOrDefault("lastIndex", "?"),
                        f.getOrDefault("failure", "null").equals("null") ? "" : "  FAILED: " + f.get("failure"));
            } catch (IOException e) {
                out.printf("%-5d %-10s%n", node.getKey(), "down");
                down++;
            }
        }
        return down == config.status().size() ? 1 : 0;
    }

    private static Map<String, String> fields(String json) {
        Map<String, String> result = new java.util.TreeMap<>();
        Matcher m = FIELD.matcher(json);
        while (m.find()) {
            result.put(m.group(1), m.group(2).replace("\"", ""));
        }
        return result;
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
        err.println("  tars server --config node1.conf   run a node until stopped");
        err.println("  tars put k v [--config FILE]      write through the cluster (default config: tars.conf)");
        err.println("  tars get k                        read, linearizably unless read.mode says otherwise");
        err.println("  tars delete k");
        err.println("  tars cas k old new                set k to new if it holds old (--absent: if k is absent)");
        err.println("  tars status                       each node's role, term, commit and applied index");
        err.println("  tars verify <data-dir>          check every checksum, checkpoints included; exit 1 if damaged");
        err.println("  tars dump-sst <file.sst>        print an SSTable's properties and entries");
        err.println("  tars dump-log <dir> [suffix]    print the records of every log segment (default .wal)");
        return 2;
    }
}
