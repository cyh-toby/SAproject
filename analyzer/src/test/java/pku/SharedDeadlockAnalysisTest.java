package pku;

import deadlock.Analyzer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import pascal.taie.Main;
import pascal.taie.World;
import picocli.CommandLine;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static deadlock.Analyzer.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated("Tai-e replaces World and the standalone report uses System.out")
class SharedDeadlockAnalysisTest {
    private static final Path SOURCES = Path.of(System.getProperty("shared.dir"));
    @TempDir Path output;

    private Analyzer.Result analyze(String option, String name, String analysis) throws IOException {
        Path file = output.resolve(name + ".txt");
        Main.main("-cp", SOURCES.toString(), option, name, "-a", analysis, "--output", file.toString());
        String id = analysis.split("=", 2)[0];
        var result = assertInstanceOf(Analyzer.Result.class, World.get().getResult(id));
        assertFalse(World.get().hasResult(id.equals("deadlock") ? "deadlock-shared" : "deadlock"));
        var report = Files.readString(file);
        assertTrue(report.startsWith(result.status() + "  <" + name + ": void main("), report);
        if (result.witness() != null) {
            assertTrue(report.contains("replay OK"), report);
            assertEquals(2, result.witness().cycle().size());
        } else {
            assertFalse(report.contains("Cycle:"), report);
        }
        return result;
    }

    @ParameterizedTest
    @CsvSource({"FlagOrder,73 -31", "FlagAfterLock,-", "ReadyJoin,17 18",
            "ReadyAfterJoin,-", "ArrayJoin,42", "ArrayOverwrite,-"})
    void solvesOnlyWhenTheGuardCanReadTheRequiredWrite(String name, String values) throws IOException {
        boolean standard = name.startsWith("Ready");
        var result = analyze(standard ? "-m" : "--input-classes", name,
                standard ? "deadlock-shared=arg-count:2" : "deadlock-shared");
        if (values.equals("-")) {
            assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
            assertNull(result.witness());
        } else {
            assertEquals(DEADLOCK, result.status(), result.reason());
            // Internal read symbols must not leak into the entry argument vector.
            assertEquals(Arrays.stream(values.split(" ")).map(Integer::valueOf).toList(),
                    result.witness().inputs());
            var report = Files.readString(output.resolve(name + ".txt"));
            assertTrue(report.lines().anyMatch(line -> line.equals("Input values: " + values)), report);
        }
    }

    @Test
    void theLightweightPassKeepsItsOriginalScope() throws IOException {
        var result = analyze("--input-classes", "FlagOrder", "deadlock");
        assertEquals(UNKNOWN, result.status(), result.reason());
        assertNull(result.witness());
    }

    @Test
    void respectsTheConfiguredThreadLimit() throws IOException {
        var result = analyze("--input-classes", "FlagOrder", "deadlock-shared=max-threads:1");
        assertEquals(UNKNOWN, result.status(), result.reason());
        assertNull(result.witness());
        assertTrue(Files.readString(output.resolve("FlagOrder.txt")).contains("MAX_THREADS=1"));
    }

    private String standalone(String... options) {
        var args = new ArrayList<>(List.of("analyze", SOURCES.resolve("ReadyJoin.java").toString()));
        args.addAll(Arrays.asList(options));
        var bytes = new ByteArrayOutputStream();
        var previous = System.out;
        try (var capture = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
            System.setOut(capture);
            assertEquals(0, new CommandLine(new deadlock.Main()).execute(args.toArray(String[]::new)));
        } finally {
            System.setOut(previous);
        }
        return bytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void standaloneModeIsOptInAndRespectsFixedArguments() {
        String plain = standalone("--arg-count", "2");
        assertTrue(plain.contains("UNKNOWN  <ReadyJoin:"), plain);
        String partial = standalone("--shared", "--arg-count", "2", "--input", "0=17");
        assertTrue(partial.contains("DEADLOCK  <ReadyJoin:"), partial);
        assertTrue(partial.lines().anyMatch(line -> line.equals("Input values: 17 18")), partial);
        String wrong = standalone("--shared", "--arg-count", "2", "--input", "0=17,1=19");
        assertTrue(wrong.contains("NO_DEADLOCK_WITHIN_BOUNDS  <ReadyJoin:"), wrong);
    }
}
