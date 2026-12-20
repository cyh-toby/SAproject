package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Program;
import deadlock.smt.SolverBatch;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Exact finite-domain comparison. No dependence on SMT, Tai-e or the replay code in the oracle. */
@Isolated("The compiled fixture uses the global Tai-e World")
class VersionedRouteTest {
    private static final Path SOURCE = Path.of(System.getProperty("benchmarks.dir"), "routing");
    private static final List<String> SERIAL = List.of("PCR", "PRC", "CPR", "CRP", "RPC", "RCP");
    @TempDir static Path classes;

    // All three operations run under the same monitor. P writes the target,
    // C copies the other cell, R observes the version and the cell atomically.
    // The only possible cycle is main joining the reader while owning target.
    private record Input(int order, int mask, int version) {
        List<String> wins() {
            var schedules = switch (order) {
                case 0 -> SERIAL;
                case 1 -> List.of("PCR");
                case 2 -> List.of("CPR");
                case 3 -> List.of("RPC", "RCP");
                case 4 -> List.of("PCR", "CPR");
                default -> throw new IllegalArgumentException();
            };
            return schedules.stream().filter(this::wins).toList();
        }

        boolean wins(String schedule) {
            boolean[] isTarget = new boolean[2];
            int stamp = 0;
            for (char op : schedule.toCharArray()) {
                switch (op) {
                    case 'P' -> {
                        isTarget[mask % 2] = true;
                        stamp = 1;
                    }
                    case 'C' -> {
                        int dest = (mask / 2) % 2;
                        isTarget[dest] = isTarget[1 - dest];
                        stamp = 2;
                    }
                    case 'R' -> { return stamp == version && isTarget[mask / 4]; }
                }
            }
            throw new AssertionError("Missing reader");
        }

        List<Integer> values() { return List.of(order, mask, version); }

        boolean matches(Map<Integer, Integer> fixed) {
            var xs = values();
            return fixed.entrySet().stream().allMatch(e -> xs.get(e.getKey()).equals(e.getValue()));
        }
    }

    private static final List<Input> positives = new ArrayList<>();

    @BeforeAll
    static void prepare() throws IOException {
        var expectedTable = new ArrayList<String>();
        expectedTable.add("class\texpected\tcycle\tinputs");
        for (int order = 0; order < 5; order++) {
            for (int mask = 0; mask < 8; mask++) {
                for (int version = 0; version < 3; version++) {
                    var input = new Input(order, mask, version);
                    boolean hit = !input.wins().isEmpty();
                    if (hit) positives.add(input);
                    String status = hit ? "DEADLOCK\t2" : "NO_DEADLOCK_WITHIN_BOUNDS\t0";
                    expectedTable.add("VersionedRoute\t" + status + "\t" + order + "," + mask + "," + version);
                }
            }
        }
        assertEquals(24, positives.size());
        assertEquals(expectedTable, Files.readAllLines(SOURCE.resolve("fixed.tsv")));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-encoding", "UTF-8",
                "-classpath", classes.toString(), "-d", classes.toString(),
                SOURCE.resolve("VersionedRoute.java").toString()));
    }

    private static Program program() {
        var p = TaiEFrontend.loadShared(classes, "VersionedRoute", -1);
        assertEquals(3, p.javaExpansion().inputs().size());
        return p;
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4})
    void allConcreteAndProjectedInputs(int order) {
        var entry = program();
        try (var batch = SolverBatch.open()) {
            for (int mask = 0; mask < 8; mask++) {
                for (int version = 0; version < 3; version++) {
                    compare(entry, Map.of(0, order, 1, mask, 2, version));
                }
                compare(entry, Map.of(0, order, 1, mask));
            }
            for (int version = 0; version < 3; version++) {
                compare(entry, Map.of(0, order, 2, version));
            }
            compare(entry, Map.of(0, order));
        }
    }

    @Test
    void synthesizeAllThreeArguments() {
        compare(program(), Map.of());
    }

    private static void compare(Program entry, Map<Integer, Integer> fixed) {
        boolean hit = positives.stream().anyMatch(input -> input.matches(fixed));
        var result = Analyzer.analyzeShared(entry, Bounds.DEFAULT, fixed, 30_000);
        assertEquals(hit ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS, result.status(), fixed + " " + result.reason());
        Candidate w = result.witness();
        if (!hit) {
            assertNull(w);
            return;
        }
        assertNotNull(w);
        assertEquals(3, w.inputs().size());
        var input = new Input(w.inputs().get(0), w.inputs().get(1), w.inputs().get(2));
        assertTrue(input.matches(fixed) && positives.contains(input), fixed + " -> " + input);

        // Match actual critical-section order, including the possibility that a
        // writer never got the monitor before the cycle was reached.
        var trace = new StringBuilder();
        int reader = -1;
        for (var step : w.prefix()) {
            if (step.kind() != REQUIRE || step.tid() == 0) continue;
            String method = step.site().method();
            if (method.contains(" put(")) trace.append('P');
            else if (method.contains(" copy(")) trace.append('C');
            else if (method.contains(" choose(")) {
                reader = step.tid();
                trace.append('R');
            } else fail("Unexpected worker lock " + step);
        }
        assertTrue(reader > 0);
        assertTrue(input.wins().stream().anyMatch(full -> full.startsWith(trace.toString())), input + " " + trace);
        assertEquals(2, w.cycle().size());
        var join = w.cycle().stream().filter(s -> s.kind() == JOIN).findFirst().orElseThrow();
        var lock = w.cycle().stream().filter(s -> s.kind() == REQUIRE).findFirst().orElseThrow();
        assertEquals(0, join.tid());
        assertEquals(reader, join.arg());
        assertEquals(reader, lock.tid());
        assertTrue(w.prefix().stream().anyMatch(s -> s.tid() == 0 && s.kind() == REQUIRE && s.arg() == lock.arg()));
    }
}
