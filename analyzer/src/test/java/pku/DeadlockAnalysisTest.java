package pku;

import deadlock.Analyzer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import pascal.taie.Main;
import pascal.taie.World;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

import static deadlock.Analyzer.Status.*;
import static org.junit.jupiter.api.Assertions.*;

/** Invoke the course launcher, including its analysis registry and result storage. */
@Isolated("Tai-e replaces the global World on each invocation")
class DeadlockAnalysisTest {
    @TempDir Path output;

    private Analyzer.Result run(String name, String analysis) throws IOException {
        Path file = output.resolve("result.txt");
        Main.main("-cp", System.getProperty("pku.dir"), "-m", name,
                "-a", analysis, "--output", file.toString());

        var world = World.get();
        assertNotNull(world.getMainMethod());
        String entry = "<" + name + ": void main(java.lang.String[])>";
        assertEquals(entry, world.getMainMethod().getSignature());
        var result = assertInstanceOf(Analyzer.Result.class, world.getResult("deadlock"));
        String report = Files.readString(file);
        assertEquals(result.status() + "  " + entry, report.lines().findFirst().orElseThrow());
        if (result.witness() == null) {
            assertFalse(report.contains("Cycle:"), report);
        } else {
            assertTrue(report.contains("replay OK"), report);
            var cycle = report.lines().filter(line -> line.startsWith("Cycle: ")).findFirst().orElseThrow();
            assertEquals(result.witness().cycle().size(), cycle.split("--> T").length - 1, cycle);
        }
        return result;
    }

    @ParameterizedTest
    @CsvSource({"LockOrder,2", "Ordered,0", "JoinWhileHolding,2", "ReentrantPair,2"})
    void analyzesOrdinaryJavaSources(String name, int length) throws IOException {
        var result = run(name, "deadlock");
        assertEquals(length == 0 ? NO_DEADLOCK_WITHIN_BOUNDS : DEADLOCK, result.status(), result.reason());
        assertEquals(length, result.waits().size());
        if (length == 0) assertNull(result.witness());
        else assertEquals(length, result.witness().cycle().size());
    }

    @Test
    void honorsTheThreadLimitFromTheAnalysisOptions() throws IOException {
        var result = run("LockOrder", "deadlock=max-threads:1");
        assertEquals(UNKNOWN, result.status(), result.reason());
        assertTrue(result.reason().contains("MAX_THREADS"), result.reason());
        assertNull(result.witness());
        var report = Files.readString(output.resolve("result.txt"));
        assertTrue(report.lines().anyMatch(line -> line.endsWith("MAX_THREADS=1")), report);
    }

    @ParameterizedTest
    @CsvSource({"--input-classes,SymbolicOrder,73 -31", "-m,SymbolicOrder,73 -31",
            "--input-classes,LabJoin,7 -2 5", "-m,NumericArgs,17 18"})
    void solvesForEntryArguments(String option, String name, String expected) throws IOException {
        Path file = output.resolve("inputs.txt");
        String analysis = name.equals("NumericArgs") ? "deadlock=arg-count:2" : "deadlock";
        Main.main("-cp", System.getProperty("pku.dir"), option, name,
                "-a", analysis, "--output", file.toString());
        var result = assertInstanceOf(Analyzer.Result.class, World.get().getResult("deadlock"));
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertEquals(Arrays.stream(expected.split(" ")).map(Integer::valueOf).toList(),
                result.witness().inputs());
        assertEquals(2, result.witness().cycle().size());
        var report = Files.readString(file);
        assertTrue(report.lines().anyMatch(line -> line.equals("Input values: " + expected)), report);
        assertTrue(report.contains("replay OK"), report);
    }

    @Test
    void aSymbolicArrayLengthIsNotPrintedAsAnExtraArgument() throws IOException {
        Path file = output.resolve("args.txt");
        Main.main("-cp", System.getProperty("pku.dir"), "-m", "NumericArgs",
                "-a", "deadlock", "--output", file.toString());
        var report = Files.readString(file);
        assertTrue(report.contains("args.length=2"), report);
        assertTrue(report.lines().anyMatch(line -> line.equals("Input values: 17 18")), report);
    }
}
