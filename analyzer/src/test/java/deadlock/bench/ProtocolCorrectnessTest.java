package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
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

/** Hand-derived protocol invariants on the actual JVM bytecode used in the JPF comparison. */
@Isolated("Tai-e uses a global World")
class ProtocolCorrectnessTest {
    private static final Path ROOT = Path.of(System.getProperty("benchmarks.dir"), "protocols");
    @TempDir static Path classes;

    private record Query(String name, Analyzer.Status expected, int cycle, int input, boolean fixed) {}

    private static List<Query> read(boolean fixed) throws IOException {
        var lines = Files.readAllLines(ROOT.resolve(fixed ? "fixed.tsv" : "cases.tsv"));
        assertEquals("class\texpected\tcycle\tinputs", lines.get(0));
        return lines.stream().skip(1).map(line -> {
            var row = line.split("\t");
            assertEquals(4, row.length, line);
            return new Query(row[0], Analyzer.Status.valueOf(row[1]), Integer.parseInt(row[2]),
                    Integer.parseInt(row[3]), fixed);
        }).toList();
    }

    @BeforeAll
    static void compile() throws IOException {
        var entries = read(false);
        var fixed = read(true);
        var args = new ArrayList<>(List.of("-proc:none", "-g", "--release", "17", "-encoding", "UTF-8",
                "-classpath", classes.toString(), "-d", classes.toString()));
        try (var files = Files.list(ROOT)) {
            assertEquals(files.map(p -> p.getFileName().toString()).filter(s -> s.endsWith(".java")).sorted().toList(),
                    entries.stream().map(q -> q.name + ".java").sorted().toList());
        }
        assertEquals(entries.size() * 2, fixed.size());
        for (var q : entries) {
            assertTrue(fixed.contains(new Query(q.name, q.expected, q.cycle, q.input, true)), q.name);
            assertTrue(fixed.contains(new Query(q.name, NO_DEADLOCK_WITHIN_BOUNDS, 0, q.input + 1, true)), q.name);
            args.add(ROOT.resolve(q.name + ".java").toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
    }

    static Stream<Query> queries() throws IOException {
        return Stream.concat(read(false).stream(), read(true).stream());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    void checkProtocol(Query q) {
        var program = TaiEFrontend.loadShared(classes, q.name, -1);
        assertEquals(1, program.javaExpansion().inputs().size());
        var result = Analyzer.analyzeShared(program, Bounds.DEFAULT, q.fixed ? Map.of(0, q.input) : Map.of(), 10_000);
        assertEquals(q.expected, result.status(), result.reason());
        assertEquals(q.cycle, result.waits().size());
        var w = result.witness();
        if (q.expected == NO_DEADLOCK_WITHIN_BOUNDS) {
            assertNull(w);
            return;
        }
        assertNotNull(w);
        assertEquals(List.of(q.input), w.inputs());
        assertEquals(q.cycle, w.cycle().size());
        int pending = q.expected == DEADLOCK ? 0 : q.name.equals("DelayedPickup") ? 2 : 1;
        assertEquals(pending, w.blocked().size());
        assertTrue(w.blocked().stream().allMatch(s -> s.kind() == REACQUIRE));

        var pre = w.prefix();
        var waits = events(pre, WAIT);
        var signals = pre.stream().filter(s -> s.kind().signals()).toList();
        var returns = events(pre, REACQUIRE);
        // Every global case leaves exactly one waiter unnotified, even if
        // another thread is already notified but cannot regain the monitor.
        assertEquals(q.expected == DEADLOCK ? 0 : 1, waits.size() - w.wakeups().size());
        switch (q.name) {
            case "TwinWake" -> {
                assertEquals(2, waits.size());
                assertNotEquals(waits.get(0).tid(), waits.get(1).tid());
                assertEquals(1, signals.size());
                assertEquals(NOTIFY, signals.get(0).kind());
                assertEquals(1, returns.size());
                assertNotEquals(returns.get(0).tid(), w.blocked().get(0).tid());
            }
            case "BroadcastDebt" -> {
                assertEquals(2, waits.size());
                assertEquals(2, signals.size());
                assertTrue(signals.stream().allMatch(s -> s.kind() == NOTIFY_ALL));
                assertEquals(Map.of(waits.get(0).eventId(), signals.get(0).eventId()), w.wakeups());
                assertTrue(pre.indexOf(signals.get(1)) < pre.indexOf(waits.get(1)));
            }
            case "SignalSwitch", "GuardedSlots" -> {
                assertEquals(2, waits.size());
                assertEquals(1, returns.size());
                var read = events(pre, READ).stream().filter(s -> pre.indexOf(s) > pre.indexOf(returns.get(0)))
                        .findFirst().orElseThrow();
                var access = result.shared().accesses().get(read.eventId());
                var write = events(pre, WRITE).stream().filter(s -> s.eventId() == access.source())
                        .findFirst().orElseThrow();
                assertNotEquals(write.tid(), read.tid());
                assertTrue(pre.indexOf(signals.get(0)) < pre.indexOf(write));
                assertTrue(pre.indexOf(write) < pre.indexOf(returns.get(0)));
                if (q.name.equals("SignalSwitch")) {
                    assertTrue(access.reference());
                    assertEquals(read.arg(), waits.get(1).arg());
                    assertNotEquals(read.arg(), signals.get(1).arg());
                } else {
                    assertFalse(access.reference());
                    assertEquals(0, read.arg());
                    assertTrue(access.location().endsWith("[0]"));
                    assertTrue(result.shared().waitDepth() >= 2);
                }
            }
            case "ReacquireTrio" -> {
                assertEquals(1, w.wakeups().size());
                assertTrue(returns.isEmpty());
                assertEquals(1, events(w.cycle(), REACQUIRE).size());
                assertEquals(1, events(w.cycle(), JOIN).size());
                assertEquals(1, events(w.cycle(), REQUIRE).size());
            }
            case "DelayedPickup" -> {
                assertEquals(2, waits.size());
                assertNotEquals(waits.get(0).arg(), waits.get(1).arg());
                assertEquals(Map.of(waits.get(0).eventId(), signals.get(0).eventId()), w.wakeups());
                assertTrue(returns.isEmpty());
                for (var wait : waits) assertTrue(w.blocked().stream().anyMatch(
                        s -> s.tid() == wait.tid() && s.arg() == wait.arg()));
            }
            case "AckRound" -> {
                assertEquals(3, waits.size());
                assertEquals(2, returns.size());
                assertEquals(waits.get(0).tid(), waits.get(2).tid());
                assertNotEquals(waits.get(0).tid(), waits.get(1).tid());
                assertEquals(Map.of(waits.get(0).eventId(), signals.get(0).eventId(),
                        waits.get(1).eventId(), signals.get(1).eventId()), w.wakeups());
            }
            case "BroadcastRing" -> {
                assertEquals(2, waits.size());
                assertEquals(1, signals.size());
                assertEquals(NOTIFY_ALL, signals.get(0).kind());
                for (var wait : waits) assertEquals(signals.get(0).eventId(), w.wakeups().get(wait.eventId()));
                assertTrue(returns.isEmpty());
                assertEquals(1, events(w.cycle(), REACQUIRE).size());
                assertEquals(1, events(w.cycle(), REQUIRE).size());
            }
            default -> fail("No witness invariant for " + q.name);
        }
    }

    private static List<Step> events(List<Step> steps, Kind kind) {
        return steps.stream().filter(s -> s.kind() == kind).toList();
    }
}
