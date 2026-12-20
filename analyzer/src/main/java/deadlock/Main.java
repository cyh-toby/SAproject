package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.frontend.JavaSource;
import deadlock.model.Bounds;
import deadlock.report.Report;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

@Command(name = "deadlock", mixinStandardHelpOptions = true,
        description = "Inspect Java bytecode or find bounded deadlocks and monitor wait blockages.")
public final class Main {
    public static void main(String[] args) {
        long start = System.nanoTime();
        try {
            var limit = CommandDeadline.parse(args);
            if (limit != null) {
                int exit = limit.run(args, start);
                if (exit != 0) System.exit(exit);
                return;
            }
        } catch (IllegalArgumentException | java.io.IOException e) {
            System.err.println(e.getMessage());
            System.exit(2);
            return;
        }
        execute(args);
    }

    /** Internal child entry, so a worker never starts another supervisor. */
    static final class Worker {
        public static void main(String[] args) {
            execute(args);
        }
    }

    private static void execute(String[] args) {
        // Keep the course launcher (including other Tai-e passes) available in the fat JAR.
        if (args.length > 0 && args[0].startsWith("-")
                && !args[0].equals("--help") && !args[0].equals("-h")) {
            pascal.taie.Main.main(args);
            return;
        }
        var cli = new CommandLine(new Main());
        cli.setExecutionExceptionHandler((error, command, parsed) -> {
            command.getErr().println(error.getMessage());
            return error instanceof IllegalArgumentException ? 2 : 1;
        });
        if (args.length == 0) {
            cli.usage(System.err);
            System.exit(2);
        }
        int status = cli.execute(args);
        if (status != 0) System.exit(status);
    }

    @Command(name = "inspect", mixinStandardHelpOptions = true,
            description = "Print a method's normal CFG size and invocation sites.")
    void inspect(@Parameters(index = "0", paramLabel = "CLASSES") Path classes,
                 @Parameters(index = "1", paramLabel = "SIGNATURE") String signature) {
        var method = TaiEFrontend.inspect(classes, signature);
        System.out.printf("%s  |  normal CFG: %d nodes%n", method.signature(), method.cfgNodes());
        for (var call : method.calls()) {
            System.out.printf("  IR %d  line %d  %s%n", call.irIndex(), call.line(), call.description());
        }
    }

    @Command(name = "analyze", mixinStandardHelpOptions = true, showDefaultValues = true,
            description = "Search for a circular wait or shared-mode global blockage and replay the witness.")
    void analyze(@Parameters(index = "0", paramLabel = "SOURCE_OR_CLASSES",
                         description = "Single Java source or root directory of compiled classes.") Path classes,
                 @Parameters(index = "1", arity = "0..1", paramLabel = "ENTRY",
                         description = "Entry class or full static signature. Optional for a single source.") String signature,
                 @Option(names = "--shared",
                         description = "Use SMT to model the SC shared heap and Object.wait/notify/notifyAll.") boolean shared,
                 @Option(names = "--arg-count", defaultValue = "-1", paramLabel = "N",
                         description = "Number of symbolic main(String[]) arguments. -1 for automatic discovery.") int argCount,
                 @Option(names = "--max-call-depth", defaultValue = "4", paramLabel = "N",
                         description = "Nested ordinary calls per thread.") int callDepth,
                 @Option(names = "--max-iterations", defaultValue = "" + Bounds.DEFAULT_MAX_ITERATIONS, paramLabel = "N",
                         description = "Total ordinary loop entries. In shared mode, pure wait loops deepen separately.") int iterations,
                 @Option(names = "--max-thread-depth", defaultValue = "3", paramLabel = "N",
                         description = "Creation depth, starting at zero.") int threadDepth,
                 @Option(names = "--max-threads", defaultValue = "16", paramLabel = "N",
                         description = "Potential threads, including the root.") int threads,
                 @Option(names = "--timeout-ms", defaultValue = "" + Analyzer.DEFAULT_TIMEOUT_MS, paramLabel = "MS",
                         description = "Whole analysis deadline in milliseconds, including loading and replay. "
                                 + "Zero uses the default.") long timeout,
                 @Option(names = "--input", split = ",", paramLabel = "INDEX=VALUE",
                         description = "Fix zero-based input arguments, e.g. --input 0=1,1=-2.") Map<Integer, Integer> fixed)
            throws java.io.IOException {
        var bounds = new Bounds(callDepth, iterations, threadDepth, threads);
        if (timeout < 0) throw new IllegalArgumentException("Timeout must be nonnegative");
        if (argCount < -1) throw new IllegalArgumentException("--arg-count must be -1 or nonnegative");
        if (fixed == null) fixed = Map.of();
        try (var source = classes.toString().endsWith(".java") ? JavaSource.compile(classes) : null) {
            if (signature == null) {
                if (source == null) throw new IllegalArgumentException("Specify a main class or method signature");
                signature = source.mainClass();
            }
            Analyzer.Result result;
            try {
                var root = source == null ? classes : source.classes();
                var program = shared ? TaiEFrontend.loadShared(root, signature, argCount)
                        : TaiEFrontend.load(root, signature, argCount);
                signature = program.entry();
                result = shared ? Analyzer.analyzeShared(program, bounds, fixed, timeout)
                        : Analyzer.analyze(program, bounds, fixed, timeout);
            } catch (RuntimeException | LinkageError e) {
                result = new Analyzer.Result(Analyzer.Status.UNKNOWN, "Front end failed: " + e,
                        null, null, List.of(), 0, 0);
            }
            Report.print(System.out, signature, bounds, fixed, result);
        }
    }
}
