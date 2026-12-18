package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Candidate.Step;
import deadlock.model.Event.Kind;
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
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Ordinary Java monitors, including waits that must resume and wait a second time. */
@Isolated("Tai-e uses a global World")
class WaitBenchmarkTest {
    private static final Path ROOT = Path.of(System.getProperty("benchmarks.dir"), "wait");
    @TempDir static Path classes;

    private record Query(String name, Analyzer.Status expected, int cycle, Integer input, boolean fixed) {
        @Override public String toString() {
            return name + (fixed ? " input=" + input : " symbolic");
        }
    }

    private static List<Query> manifest(boolean fixed) throws IOException {
        var rows = Files.readAllLines(ROOT.resolve(fixed ? "fixed.tsv" : "cases.tsv"));
        assertEquals("class\texpected\tcycle\tinputs", rows.get(0));
        return rows.stream().skip(1).map(row -> {
            var fields = row.split("\t");
            assertEquals(4, fields.length, row);
            return new Query(fields[0], Analyzer.Status.valueOf(fields[1]), Integer.parseInt(fields[2]),
                    fields[3].equals("-") ? null : Integer.valueOf(fields[3]), fixed);
        }).toList();
    }

    @BeforeAll
    static void compile() throws IOException {
        var entries = manifest(false);
        var names = entries.stream().map(Query::name).sorted().toList();
        try (var files = Files.list(ROOT)) {
            assertEquals(files.map(p -> p.getFileName().toString()).filter(s -> s.endsWith(".java")).sorted().toList(),
                    names.stream().map(s -> s + ".java").toList());
        }
        var fixed = manifest(true);
        assertEquals(names, fixed.stream().map(Query::name).distinct().sorted().toList());
        for (var entry : entries) {
            var cases = fixed.stream().filter(q -> q.name.equals(entry.name)).toList();
            assertEquals(2, cases.size(), entry.name);
            assertEquals(2, cases.stream().map(Query::input).distinct().count(), entry.name);
            assertTrue(cases.stream().anyMatch(q -> q.input == 0 && q.expected == NO_DEADLOCK_WITHIN_BOUNDS));
            assertTrue(cases.stream().anyMatch(q -> q.expected == entry.expected
                    && (entry.input == null || entry.input.equals(q.input))), entry.name);
        }
        var args = new ArrayList<>(List.of("-proc:none", "-g", "--release", "17", "-encoding", "UTF-8",
                "-classpath", classes.toString(), "-d", classes.toString()));
        names.forEach(name -> args.add(ROOT.resolve(name + ".java").toString()));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
    }

    static Stream<Query> queries() throws IOException {
        return Stream.concat(manifest(false).stream(), manifest(true).stream());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    void analyzeWaits(Query query) {
        var p = TaiEFrontend.loadShared(classes, query.name, -1);
        assertEquals(1, p.javaExpansion().inputs().size());
        Map<Integer, Integer> fixed = query.fixed ? Map.of(0, query.input) : Map.of();
        var r = Analyzer.analyzeShared(p, Bounds.DEFAULT, fixed, 10_000);
        assertEquals(query.expected, r.status(), r.reason());
        assertNotNull(r.shared());
        assertEquals(query.cycle, r.waits().size());
        var w = r.witness();
        if (r.status() == NO_DEADLOCK_WITHIN_BOUNDS) {
            assertNull(w);
            return;
        }

        assertNotNull(w);
        assertEquals(List.of(query.input), w.inputs());
        assertEquals(query.cycle, w.cycle().size());
        assertEquals(r.status() == GLOBAL_BLOCKED, !w.blocked().isEmpty());
        assertTrue(count(w.prefix(), WAIT) > 0);
        if (r.status() == GLOBAL_BLOCKED) {
            assertTrue(count(w.blocked(), REACQUIRE) > 0);
            assertTrue(count(w.prefix(), WAIT) > w.wakeups().size());
        }
        checkProtocol(query.name, w);
    }

    private static long count(List<Step> steps, Kind kind) {
        return steps.stream().filter(step -> step.kind() == kind).count();
    }

    private static void checkProtocol(String name, Candidate w) {
        var pre = w.prefix();
        switch (name) {
            case "LostSignal", "OtherMonitor" -> {
                assertEquals(1, w.blocked().size());
                assertTrue(w.wakeups().isEmpty());
                var signal = pre.stream().filter(s -> s.kind().signals()).findFirst().orElseThrow();
                var wait = pre.stream().filter(s -> s.kind() == WAIT).findFirst().orElseThrow();
                if (name.equals("LostSignal")) {
                    assertEquals(wait.arg(), signal.arg());
                    assertTrue(pre.indexOf(signal) < pre.indexOf(wait));
                } else assertNotEquals(wait.arg(), signal.arg());
            }
            case "OuterMonitor" -> {
                assertEquals(2, w.blocked().size());
                assertEquals(1, count(w.blocked(), REQUIRE));
                assertTrue(w.wakeups().isEmpty());
            }
            case "WrongWaiter", "MesaRetry" -> {
                boolean wrong = name.equals("WrongWaiter");
                assertEquals(wrong ? 3 : 1, w.blocked().size());
                assertEquals(wrong ? 3 : 2, count(pre, WAIT));
                assertEquals(1, w.wakeups().size());
                var first = pre.stream().filter(s -> w.wakeups().containsKey(s.eventId())).findFirst().orElseThrow();
                var resumed = pre.stream().filter(s -> s.kind() == REACQUIRE).findFirst().orElseThrow();
                assertEquals(first.tid(), resumed.tid());
                assertTrue(pre.stream().skip(pre.indexOf(resumed) + 1L)
                        .anyMatch(s -> s.kind() == WAIT && s.tid() == first.tid() && s.arg() == first.arg()));
            }
            case "ReacquireCycle" -> {
                assertEquals(1, w.wakeups().size());
                assertEquals(1, count(w.cycle(), REACQUIRE));
                assertEquals(1, count(w.cycle(), REQUIRE));
            }
            case "JoinBeforeUnlock" -> {
                assertEquals(2, w.wakeups().size());
                assertEquals(1, count(w.cycle(), REACQUIRE));
                assertEquals(1, count(w.cycle(), JOIN));
            }
            case "ReentrantJoin" -> {
                assertEquals(1, count(pre, REACQUIRE));
                assertEquals(1, count(w.cycle(), REQUIRE));
                assertEquals(1, count(w.cycle(), JOIN));
            }
            default -> fail("Unexpected positive " + name);
        }
    }
}
