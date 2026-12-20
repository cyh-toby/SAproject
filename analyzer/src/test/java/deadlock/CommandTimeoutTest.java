package deadlock;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import pascal.taie.WorldBuilder;
import pascal.taie.config.Options;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** Start the public launcher in its own JVM, including the worker and its output handling. */
class CommandTimeoutTest {
    private static final Path SOURCES = Path.of(System.getProperty("benchmarks.dir"), "heap");
    private static final String SOURCE = SOURCES.resolve("AccountSignal.java").toString();
    @TempDir Path work;

    private String run(long guardSeconds, String... args) throws Exception {
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=2", "-Dfile.encoding=UTF-8",
                "-Djava.library.path=" + System.getProperty("java.library.path"),
                "-cp", System.getProperty("cli.classpath") + File.pathSeparator
                        + Path.of(getClass().getProtectionDomain().getCodeSource().getLocation().toURI()),
                "deadlock.Main"));
        command.addAll(List.of(args));
        Path out = work.resolve("stdout"), err = work.resolve("stderr");
        var process = new ProcessBuilder(command).directory(work.toFile())
                .redirectOutput(out.toFile()).redirectError(err.toFile()).start();
        try {
            assertTrue(process.waitFor(guardSeconds, TimeUnit.SECONDS), "Launcher exceeded outer test limit");
            String stdout = Files.readString(out), stderr = Files.readString(err);
            assertEquals(0, process.exitValue(), stderr + stdout);
            assertFalse(stderr.contains("UNKNOWN") || stderr.contains("replay OK"), stderr);
            return stdout;
        } finally {
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static void timeout(String report, String subject) {
        // Exactly one verdict and one reason. No stale file, worker log or partial witness.
        assertEquals(List.of("UNKNOWN  " + subject, "Reason: analysis timeout after 1 ms (wall clock)"),
                report.lines().toList(), report);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void singleSourceIncludesCompilationInDeadline(boolean shared) throws Exception {
        String stdout = shared
                ? run(15, "analyze", SOURCE, "--shared", "--timeout-ms=1")
                : run(15, "analyze", SOURCE, "--timeout-ms", "1");
        timeout(stdout, SOURCE);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void courseLauncherPublishesOnlyTimeout(boolean shared) throws Exception {
        Path result = work.resolve("analysis result.txt");
        if (shared) Files.writeString(result, "DEADLOCK  stale\nInput values: 73\nCycle: T0\n");
        String stdout = shared
                ? run(15, "-cp", SOURCES.toString(), "-m", "AccountSignal", "-a",
                        "deadlock-shared=arg-count:1;timeout-ms:1", "--output", result.toString())
                : run(15, "-cp", SOURCES.toString(), "-m", "AccountSignal",
                        "--analysis=deadlock=timeout-ms:1", "--output=" + result);
        timeout(stdout, "AccountSignal");
        assertEquals(stdout, Files.readString(result));
    }

    @Test
    void bothModesHaveFiniteDefaults() {
        assertEquals(30_000, Analyzer.DEFAULT_TIMEOUT_MS);
        for (var args : List.of(new String[]{"analyze", SOURCE},
                new String[]{"analyze", SOURCE, "--shared", "--timeout-ms=0"},
                new String[]{"-a", "deadlock"}, new String[]{"-a", "deadlock-shared=timeout-ms:0"})) {
            assertEquals(Analyzer.DEFAULT_TIMEOUT_MS, CommandDeadline.parse(args).millis());
        }
        assertThrows(IllegalArgumentException.class,
                () -> CommandDeadline.parse(new String[]{"analyze", SOURCE, "--timeout-ms", "-1"}));
        assertThrows(IllegalArgumentException.class,
                () -> CommandDeadline.parse(new String[]{"-a", "deadlock=timeout-ms:-1"}));
        assertNull(CommandDeadline.parse(new String[]{"-a", "pta"}));
    }

    /** Simulate a loader that never reaches the solver and ignores cancellation. */
    public static final class StuckBuilder implements WorldBuilder {
        @Override public void build(Options options) {
            try {
                Files.writeString(Path.of("worker.pid"), Long.toString(ProcessHandle.current().pid()));
                System.out.println("DEADLOCK  incomplete report");
                System.out.flush();
                for (;;) {
                    try {
                        Thread.sleep(60_000);
                    } catch (InterruptedException ignored) {
                        // Intentionally ignore interruption.
                    }
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @Test
    void hardDeadlineKillsStuckFrontEndAndDiscardsPartialOutput() throws Exception {
        var stdout = run(15, "-cp", SOURCES.toString(), "-m", "AccountSignal", "--world-builder",
                StuckBuilder.class.getName(), "-a", "deadlock=timeout-ms:5000");
        assertEquals(List.of("UNKNOWN  AccountSignal", "Reason: analysis timeout after 5000 ms (wall clock)"),
                stdout.lines().toList(), stdout);
        assertEquals(stdout, Files.readString(work.resolve("result.txt")));
        long pid = Long.parseLong(Files.readString(work.resolve("worker.pid")));
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void completedWorkerPublishesOneReplayedWitness() throws Exception {
        String report = run(45, "analyze", SOURCE, "--shared", "--timeout-ms", "30000");
        assertTrue(report.contains("MAX_TOTAL_LOOP_ITERATIONS=7 "), report);
        assertEquals(1, report.lines().filter(s -> s.startsWith("DEADLOCK  <AccountSignal:")).count(), report);
        assertTrue(report.lines().anyMatch(s -> s.equals("Input values: 73")), report);
        assertTrue(report.contains("replay OK"), report);
        assertEquals(1, report.lines().filter(s -> s.startsWith("Cycle: ")).count(), report);
        assertFalse(report.contains("UNKNOWN"), report);
    }

    @ParameterizedTest
    @ValueSource(strings = {"deadlock", "deadlock-shared"})
    void courseLauncherReachesTheSeventhEntryByDefault(String analysis) throws Exception {
        Files.writeString(work.resolve("Seven.java"), """
                public class Seven {
                    public static void main(String[] args) throws InterruptedException {
                        int i = 0;
                        while (i < 2) i++;
                        while (i < 7) i++;
                        Thread.currentThread().join();
                    }
                }
                """);
        String report = run(45, "-cp", work.toString(), "-m", "Seven", "-a", analysis);
        assertTrue(report.contains("MAX_TOTAL_LOOP_ITERATIONS=7 "), report);
        assertTrue(report.contains("DEADLOCK  <Seven:") && report.contains("replay OK"), report);
    }
}
