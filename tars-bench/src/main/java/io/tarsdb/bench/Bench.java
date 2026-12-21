package io.tarsdb.bench;

import java.util.Arrays;

/**
 * The benchmark jar's entry point:
 *
 * <pre>
 *   java -jar tars-bench.jar engine  [flags]   single-node engines, TarsDB against RocksDB (design 15.3)
 *   java -jar tars-bench.jar cluster [flags]   replicated clusters under open-loop load (design 15.4)
 * </pre>
 */
public final class Bench {

    private Bench() {}

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            System.err.println("usage: java -jar tars-bench.jar (engine|cluster) [flags]; add --help for the flags");
            System.exit(2);
        }
        String[] rest = Arrays.copyOfRange(args, 1, args.length);
        switch (args[0]) {
            case "engine" -> EngineBench.main(rest);
            case "cluster" -> ClusterBench.main(rest);
            default -> {
                System.err.println("unknown benchmark: " + args[0] + " (engine or cluster)");
                System.exit(2);
            }
        }
    }
}
