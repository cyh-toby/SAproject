package deadlock;

import deadlock.report.Report;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Wall-clock guard for both public command formats. A native solver call,
 * class loader or shutdown hook may never observe a Java interrupt.
 */
record CommandDeadline(long millis, String subject, Path report) {

    /** Get the budget before loading either front end. Leave other Tai-e passes alone. */
    static CommandDeadline parse(String[] args) {
        if (args.length == 0) return null;
        boolean standalone = args[0].equals("analyze");
        if (!standalone && !args[0].startsWith("-")) return null;
        boolean deadlock = standalone;
        String subject = null;
        String output = "result.txt";
        long limit = Analyzer.DEFAULT_TIMEOUT_MS;
        for (int i = standalone ? 1 : 0; i < args.length; i++) {
            String arg = args[i];
            if (arg.equals("--help") || arg.equals("-h")) return null;
            if (standalone) {
                if (arg.equals("--")) break;
                if (arg.equals("--timeout-ms")) limit = parseLimit(next(args, ++i));
                else if (arg.startsWith("--timeout-ms=")) limit = parseLimit(arg.substring("--timeout-ms=".length()));
                else if (arg.startsWith("--") && !arg.equals("--shared") && !arg.contains("=")) i++;
                else if (!arg.startsWith("-")) subject = arg;
                continue;
            }
            if (arg.equals("-g") || arg.equals("--gen-plan-file")) return null;
            if (arg.equals("--output")) output = next(args, ++i);
            else if (arg.startsWith("--output=")) output = arg.substring("--output=".length());
            else if (arg.equals("-m") || arg.equals("--main-class") || arg.equals("--input-classes")) {
                subject = next(args, ++i);
            } else if (arg.startsWith("--main-class=") || arg.startsWith("--input-classes=")) {
                subject = arg.substring(arg.indexOf('=') + 1);
            } else {
                String pass;
                if (arg.equals("-a") || arg.equals("--analysis")) pass = next(args, ++i);
                else if (arg.startsWith("--analysis=")) pass = arg.substring("--analysis=".length());
                else if (arg.startsWith("-a=")) pass = arg.substring(3);
                else if (arg.startsWith("-adeadlock")) pass = arg.substring(2);
                else continue;
                var parts = pass.split("=", 2);
                if (!parts[0].equals("deadlock") && !parts[0].equals("deadlock-shared")) continue;
                long budget = Analyzer.DEFAULT_TIMEOUT_MS;
                if (parts.length == 2) {
                    for (var option : parts[1].split(";")) {
                        var kv = option.split(":", 2);
                        if (kv.length == 2 && kv[0].strip().equals("timeout-ms")) {
                            budget = parseLimit(kv[1].strip());
                        }
                    }
                }
                limit = deadlock ? Math.min(limit, budget) : budget;
                deadlock = true;
            }
        }
        if (!deadlock) return null;
        return new CommandDeadline(limit, subject == null ? "Java analysis" : subject,
                standalone ? null : Path.of(output));
    }

    private static String next(String[] args, int i) {
        if (i == args.length) throw new IllegalArgumentException("Missing value for " + args[i - 1]);
        return args[i];
    }

    private static long parseLimit(String value) {
        try {
            return Analyzer.timeoutMillis(Long.parseLong(value));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("Expected a nonnegative integer for timeout-ms: " + value);
        }
    }

    int run(String[] args, long start) throws IOException {
        String timeout = "timeout after " + millis + " ms";
        if (remaining(start) <= 0) return unknown(timeout);
        var scratch = Files.createTempDirectory("deadlock-run-");
        try {
            var log = scratch.resolve("stdout");
            var result = scratch.resolve("report");
            var builder = worker(args, scratch, result).redirectOutput(log.toFile())
                    .redirectError(ProcessBuilder.Redirect.INHERIT)
                    .redirectInput(ProcessBuilder.Redirect.INHERIT);
            if (remaining(start) <= 0) return unknown(timeout);
            Process process = builder.start();
            Thread shutdown = new Thread(process::destroyForcibly, "deadlock-worker-cleanup");
            try {
                Runtime.getRuntime().addShutdownHook(shutdown);
                long budget = remaining(start);
                if (budget <= 0 || !process.waitFor(budget, TimeUnit.NANOSECONDS) || remaining(start) <= 0) {
                    stop(process);
                    return unknown(timeout);
                }
                // Publish only the completed worker's output. No partial witness
                // or stale Tai-e result may accompany a timeout.
                if (report != null && Files.isRegularFile(result)) {
                    Files.createDirectories(report.toAbsolutePath().getParent());
                    try (var out = Files.newOutputStream(report)) {
                        Files.copy(result, out);
                    }
                }
                Files.copy(log, System.out);
                System.out.flush();
                return process.exitValue();
            } catch (InterruptedException interrupted) {
                stop(process);
                Thread.currentThread().interrupt();
                return unknown("interrupted");
            } finally {
                if (process.isAlive()) process.destroyForcibly();
                Runtime.getRuntime().removeShutdownHook(shutdown);
            }
        } finally {
            // The worker's javac directory can survive a forced termination.
            try (var files = Files.walk(scratch)) {
                for (var file : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(file);
            } catch (IOException e) {
                System.err.println("Could not remove temporary analysis files: " + e.getMessage());
            }
        }
    }

    private long remaining(long start) {
        return TimeUnit.MILLISECONDS.toNanos(millis) - (System.nanoTime() - start);
    }

    private ProcessBuilder worker(String[] args, Path scratch, Path result) {
        var cmd = new ArrayList<String>();
        cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        // Preserve resource limits and native lookup without rerunning debugger
        // agents, inheriting a Gradle worker entry point or invoking a shell.
        for (String opt : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (opt.startsWith("-Xmx") || opt.startsWith("-Xss") || opt.startsWith("-XX:ActiveProcessorCount=")
                    || opt.startsWith("-XX:TieredStopAtLevel=") || opt.equals("-ea")) cmd.add(opt);
        }
        for (var key : List.of("java.library.path", "file.encoding", "user.language", "user.country")) {
            if (System.getProperty(key) != null) cmd.add("-D" + key + "=" + System.getProperty(key));
        }
        cmd.add("-Djava.io.tmpdir=" + scratch);
        if (report != null) cmd.add("-D" + Report.WORKER_REPORT + "=" + result);
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(Main.Worker.class.getName());
        cmd.addAll(Arrays.asList(args));
        return new ProcessBuilder(cmd);
    }

    private static void stop(Process process) {
        process.destroyForcibly();
        try {
            process.waitFor(250, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private int unknown(String reason) throws IOException {
        String message = "UNKNOWN  " + subject + System.lineSeparator()
                + "Reason: analysis " + reason + " (wall clock)" + System.lineSeparator();
        System.out.print(message);
        if (report != null) {
            Files.createDirectories(report.toAbsolutePath().getParent());
            Files.writeString(report, message, StandardCharsets.UTF_8);
        }
        return 0;
    }
}
