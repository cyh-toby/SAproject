package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static deadlock.bench.ScheduleOracle.*;
import static org.junit.jupiter.api.Assertions.*;

/** Independent scripts transcribed from the synchronization protocols, not the analyzed IR. */
@Tag("benchmark")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CatalogTest {
    private static final Path CLASSES = Path.of(System.getProperty("subjects.dir"));
    private final List<String> results = new ArrayList<>(List.of(
            "origin\tmethod\tinput\texpected\tactual\tchecked_states\tthreads\tevents\tsolver_us\tanalysis_us\twitness_input\tcycle_size\treason"));

    private record Case(String source, String method, String input, int ring, ScheduleOracle oracle) {
        String signature() {
            String owner = source.equals("CERT") || source.equals("LOCAL") ? "ProtocolModels" : "PublishedPatterns";
            return "<" + owner + ": void " + method + "(int)>";
        }

        @Override public String toString() { return source + "/" + method + "(" + input + ")"; }
    }

    private static Action parse(String op) {
        int target = Integer.parseInt(op.substring(1));
        return switch (op.charAt(0)) {
            case '+' -> take(target);
            case '-' -> drop(target);
            case 'C' -> start(target);
            case 'J' -> join(target);
            default -> throw new IllegalArgumentException(op);
        };
    }

    private static List<Action> script(String text) {
        if (text.equals(".")) return List.of();
        return Arrays.stream(text.split(" ")).map(CatalogTest::parse).toList();
    }

    private static List<Case> catalog() throws IOException {
        try (var in = CatalogTest.class.getResourceAsStream("/benchmarks/catalog.tsv")) {
            assertNotNull(in, "Missing catalog.tsv in test resources");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines().skip(1).map(line -> {
                var cols = line.split("\t");
                var rows = Arrays.stream(cols[4].split(" / ")).map(CatalogTest::script).toList();
                return new Case(cols[0], cols[1], cols[2], Integer.parseInt(cols[3]), new ScheduleOracle(rows));
            }).toList();
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("catalog")
    void matchesRecordedProtocol(Case spec) {
        var query = spec.input.equals("*") ? Map.<Integer, Integer>of() : Map.of(0, Integer.valueOf(spec.input));
        var answer = spec.oracle.search();
        assertEquals(spec.ring != 0, answer.deadlock(), "Label disagrees with exhaustive search");
        check(spec, query, spec.input, answer.states());
    }

    /** The representatives in catalog.tsv cover the complete control/lock partitions of these methods. */
    @ParameterizedTest
    @ValueSource(strings = {
            "adjacent", "relay", "switched", "incompatible", "stripes", "neighbors"})
    void symbolicSearchMatchesUnionOfPartitions(String method) throws IOException {
        var cases = catalog().stream().filter(c -> c.method.equals(method)).toList();
        var any = cases.stream().filter(c -> c.ring != 0).findFirst().orElse(cases.get(0));
        var result = check(any, Map.of(), "symbolic", 0);
        for (var c : cases) {
            assertEquals(c.oracle.scripts(), selected(result.graph(), Integer.parseInt(c.input), 0),
                    "Lost an input partition of the symbolic graph: " + c);
        }
        if (result.witness() == null) return;
        int x = result.witness().inputs().get(0);
        int key = switch (method) {
            case "adjacent" -> x == 0 || x == 1 ? x : 2;
            case "relay" -> x > 0 ? 1 : 0;
            case "switched" -> x == 42 ? 42 : 0;
            case "stripes" -> x & 7;
            default -> throw new AssertionError("Unexpected deadlock in " + method);
        };
        var actual = cases.stream().filter(c -> Integer.parseInt(c.input) == key).findFirst().orElseThrow();
        assertNotEquals(0, actual.ring, "The chosen input must lie in a deadlocking partition");
        verify(actual, result, x);
    }

    private Analyzer.Result check(Case spec, Map<Integer, Integer> fixed, String label, int states) {
        var program = TaiEFrontend.load(CLASSES, spec.signature());
        var result = Analyzer.analyze(program, Bounds.DEFAULT, fixed, 10_000);
        var expected = spec.ring > 0 ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS;
        var w = result.witness();
        var g = result.graph();
        results.add(String.join("\t", spec.source, spec.method, label, expected.name(), result.status().name(),
                states == 0 ? "" : Integer.toString(states), g == null ? "" : Integer.toString(g.threadCount()),
                g == null ? "" : Integer.toString(g.events().size()), Long.toString(result.solverNanos() / 1000),
                Long.toString(result.elapsedNanos() / 1000), w == null ? "" : w.inputs().get(0).toString(),
                w == null ? "" : Integer.toString(w.cycle().size()), result.reason().replaceAll("[\\t\\r\\n]", " ")));
        assertEquals(expected, result.status(), result.reason());
        if (states > 0) {
            int x = fixed.getOrDefault(0, w == null ? 0 : w.inputs().get(0));
            verify(spec, result, x);
        }
        return result;
    }

    private static void verify(Case spec, Analyzer.Result result, int x) {
        // Check the whole selected local trace even for negatives. Missing a lock
        // or silently cutting a worker must not pass just because the verdict matches.
        assertEquals(spec.oracle.scripts(), selected(result.graph(), x, spec.method.equals("arrayLoop") ? 2 : 0));
        Candidate w = result.witness();
        if (w != null) {
            assertEquals(List.of(x), w.inputs());
            assertEquals(spec.ring, w.cycle().size());
            assertTrue(spec.oracle.accepts(moves(w.prefix()), moves(w.cycle())), "Invalid schedule or wait ring");
        }
    }

    private static List<Move> moves(List<Candidate.Step> steps) {
        return steps.stream().filter(s -> s.kind() != deadlock.model.Event.Kind.ITER)
                .map(s -> new Move(s.tid(), Kind.valueOf(s.kind().name()), s.arg())).toList();
    }

    private static List<List<Action>> selected(EventGraph graph, int x, int expectedIterations) {
        var values = List.of(x);
        var cache = new IdentityHashMap<Expr, Integer>();
        var roles = new HashMap<Integer, Integer>();
        roles.put(0, 0);
        var exited = new HashSet<Integer>();
        int iterations = 0;
        List<List<Action>> rows = new ArrayList<>();
        rows.add(new ArrayList<>());
        for (var e : graph.events()) {
            if (e.guard().evaluate(values, cache) == 0) continue;
            assertFalse(exited.contains(e.tid()), "Active event after EXIT at " + e.site());
            assertTrue(roles.containsKey(e.tid()), "Event in an uncreated thread");
            var row = rows.get(roles.get(e.tid()));
            int arg = e.arg().evaluate(values, cache);
            switch (e.kind()) {
                case CREATE -> {
                    int child = rows.size();
                    assertNull(roles.put(arg, child));
                    row.add(start(child));
                    rows.add(new ArrayList<>());
                }
                case JOIN -> row.add(join(roles.get(arg)));
                case REQUIRE -> row.add(take(arg));
                case RELEASE -> row.add(drop(arg));
                case CUT -> fail("Selected trace truncated at " + e.site() + " " + e.reason());
                case ITER -> iterations++;
                case EXIT -> exited.add(e.tid());
            }
        }
        assertEquals(roles.keySet(), exited, "Every selected thread needs an EXIT");
        assertEquals(expectedIterations, iterations);
        return rows;
    }

    @AfterAll
    void saveReport() throws IOException {
        String output = System.getProperty("deadlock.bench.output");
        if (output != null) {
            Files.createDirectories(Path.of(output));
            Files.write(Path.of(output, "catalog.tsv"), results, StandardCharsets.UTF_8);
        }
    }
}
