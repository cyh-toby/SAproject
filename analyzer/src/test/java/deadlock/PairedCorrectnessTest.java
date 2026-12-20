package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Both back ends must independently agree with the unique trigger of each protocol. */
@Isolated("Tai-e uses a global World")
class PairedCorrectnessTest {
    private static final Path SOURCES = Path.of(System.getProperty("benchmarks.dir"), "paired");
    @TempDir static Path classes;

    // Derive the unique input without querying the analyzer or reading a solver model.
    // See benchmarks/paired/README.md for the corresponding scheduling arguments.
    private enum Pair {
        ROTATE("RotatedOverlap", "RotatedSerial", 2, Integer.rotateRight(0xc0000000, 31), -1),
        DIVIDE("DivisionAlias", "DivisionDistinct", 2, Integer.MIN_VALUE, -2 * 4 - 3),
        INLINE("InlineSelfJoin", "StartedParentJoin", 1, 153 / 3, (153 / 3) ^ 204),
        RECURSE("RecursiveTriangle", "RecursiveFold", 3, (14 + 32) / 2, (14 - 32) / 2);

        final String trigger;
        final String control;
        final int length;
        final List<Integer> key;

        Pair(String trigger, String control, int length, int x, int y) {
            this.trigger = trigger;
            this.control = control;
            this.length = length;
            key = List.of(x, y);
        }

        static Pair find(String name) {
            for (var pair : values()) {
                if (name.equals(pair.trigger) || name.equals(pair.control)) return pair;
            }
            throw new IllegalArgumentException("Unexpected benchmark " + name);
        }
    }

    private record Query(String name, Map<Integer, Integer> fixed) {
        boolean positive() {
            var pair = Pair.find(name);
            return name.equals(pair.trigger) && fixed.entrySet().stream()
                    .allMatch(e -> pair.key.get(e.getKey()).equals(e.getValue()));
        }

        @Override public String toString() {
            return name + (fixed.isEmpty() ? " symbolic" : " " + fixed);
        }
    }

    @BeforeAll
    static void compile() throws IOException {
        var args = new ArrayList<>(List.of("-proc:none", "-g", "--release", "17", "-encoding", "UTF-8",
                "-classpath", classes.toString(), "-d", classes.toString()));
        for (var pair : Pair.values()) {
            args.add(SOURCES.resolve(pair.trigger + ".java").toString());
            args.add(SOURCES.resolve(pair.control + ".java").toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
    }

    private static List<Query> manifest(boolean fixed) throws IOException {
        var lines = Files.readAllLines(SOURCES.resolve(fixed ? "fixed.tsv" : "cases.tsv"));
        assertEquals("class\texpected\tcycle\tinputs", lines.get(0));
        var cases = new ArrayList<Query>();
        for (String row : lines.subList(1, lines.size())) {
            var fields = row.split("\t");
            var pair = Pair.find(fields[0]);
            var values = fields[3].split(",");
            var query = new Query(fields[0], fixed
                    ? Map.of(0, Integer.parseInt(values[0]), 1, Integer.parseInt(values[1])) : Map.of());
            boolean hit = query.positive();
            assertEquals(hit ? DEADLOCK.name() : NO_DEADLOCK_WITHIN_BOUNDS.name(), fields[1], row);
            assertEquals(hit ? pair.length : 0, Integer.parseInt(fields[2]), row);
            if (!fixed) assertEquals(hit ? pair.key.get(0) + "," + pair.key.get(1) : "-", fields[3]);
            cases.add(query);
        }
        assertEquals(fixed ? 26 : 8, cases.size());
        assertEquals(cases.size(), new HashSet<>(cases).size());
        assertEquals(4, cases.stream().filter(Query::positive).count());
        return cases;
    }

    static Stream<Object[]> queries() throws IOException {
        var cases = new ArrayList<>(manifest(false));
        cases.addAll(manifest(true));
        for (var pair : Pair.values()) {
            for (var name : List.of(pair.trigger, pair.control)) {
                for (int slot = 0; slot < 2; ++slot) {
                    int key = pair.key.get(slot);
                    cases.add(new Query(name, Map.of(slot, key)));
                    cases.add(new Query(name, Map.of(slot, key ^ 1)));
                }
            }
        }
        assertEquals(66, cases.size());
        assertEquals(16, cases.stream().filter(Query::positive).count());
        return cases.stream().flatMap(q -> Stream.of(new Object[]{q, false}, new Object[]{q, true}));
    }

    @ParameterizedTest(name = "{0} shared={1}")
    @MethodSource("queries")
    void checkInputAndCycle(Query query, boolean shared) {
        var program = shared ? TaiEFrontend.loadShared(classes, query.name, -1)
                : TaiEFrontend.load(classes, query.name);
        assertEquals(2, program.javaExpansion().inputs().size());
        var result = shared ? Analyzer.analyzeShared(program, Bounds.DEFAULT, query.fixed, 10_000)
                : Analyzer.analyze(program, Bounds.DEFAULT, query.fixed, 10_000);
        assertEquals(query.positive() ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        assertEquals(shared, result.shared() != null);
        if (!query.positive()) {
            assertNull(result.witness());
            assertTrue(result.waits().isEmpty());
            return;
        }
        var pair = Pair.find(query.name);
        var witness = result.witness();
        assertEquals(pair.key, witness.inputs());
        assertEquals(pair.length, result.waits().size());
        var cycle = witness.cycle();
        assertEquals(pair.length, cycle.size());
        assertEquals(pair.length, cycle.stream().map(Candidate.Step::tid).distinct().count());
        assertTrue(witness.blocked().isEmpty());
        switch (pair) {
            case ROTATE, RECURSE -> {
                // Different threads wait at the same IR site but on distinct monitors.
                assertTrue(cycle.stream().allMatch(s -> s.kind() == REQUIRE));
                assertEquals(1, cycle.stream().map(Candidate.Step::site).distinct().count());
                assertEquals(pair.length, cycle.stream().map(Candidate.Step::arg).distinct().count());
                if (pair == Pair.RECURSE) {
                    // The first acquisition survives both recursive reentries.
                    for (var edge : result.waits()) {
                        assertEquals(1, edge.acquisition().site().calls().size());
                        assertEquals(3, edge.request().site().calls().size());
                    }
                    assertEquals(3, witness.prefix().stream().filter(s -> s.kind() == REQUIRE).count());
                }
            }
            case DIVIDE -> {
                assertTrue(cycle.stream().anyMatch(s -> s.kind() == JOIN && s.tid() == 0 && s.arg() == 1));
                assertTrue(cycle.stream().anyMatch(s -> s.kind() == REQUIRE && s.tid() == 1));
            }
            case INLINE -> {
                var self = cycle.get(0);
                assertEquals(JOIN, self.kind());
                assertEquals(0, self.tid());
                assertEquals(self.tid(), self.arg());
                assertTrue(witness.prefix().stream().noneMatch(s -> s.kind() == CREATE));
            }
        }
    }
}
