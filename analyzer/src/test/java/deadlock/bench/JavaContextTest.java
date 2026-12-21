package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Event;
import deadlock.model.Expr;
import deadlock.model.SourceSite;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Repeated visits to one IR instruction can denote different events, locks and threads. */
@Tag("benchmark")
class JavaContextTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var root = Path.of(System.getProperty("benchmarks.dir"), "contexts");
        var args = new java.util.ArrayList<>(List.of("-proc:none", "--release", "17", "-g",
                "-classpath", classes.toString(), "-d", classes.toString()));
        try (var files = Files.list(root)) {
            files.filter(p -> p.toString().endsWith(".java")).sorted().map(Path::toString).forEach(args::add);
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
    }

    private static Analyzer.Result analyze(String name, Map<Integer, Integer> fixed, Analyzer.Status expected) {
        var result = Analyzer.analyze(TaiEFrontend.load(classes, "contexts." + name), Bounds.DEFAULT, fixed, 10_000);
        assertEquals(expected, result.status(), result.reason());
        assertTrue(result.graph().javaThreads());
        var events = result.graph().events();
        assertEquals(events.size(), events.stream().map(Event::id).distinct().count());
        assertFalse(events.stream().anyMatch(e -> e.kind() == CUT));
        return result;
    }

    private static List<Event> events(Analyzer.Result result, int tid, Event.Kind kind) {
        return result.graph().events().stream().filter(e -> e.tid() == tid && e.kind() == kind).toList();
    }

    private static List<Event.Kind> trace(Analyzer.Result result, int tid) {
        // The symbolic graph contains both join sites. Select the trace for the reported input.
        var values = new IdentityHashMap<Expr, Integer>();
        return result.graph().events().stream().filter(e -> e.tid() == tid)
                .filter(e -> result.witness() == null || e.guard().evaluate(result.witness().inputs(), values) != 0)
                .map(Event::kind).toList();
    }

    private static void sameInstruction(SourceSite first, SourceSite next) {
        assertTrue(first.line() > 0);
        assertEquals(first.line(), next.line());
        assertEquals(first.method(), next.method());
        assertEquals(first.index(), next.index());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RecursiveMonitor", "RecursiveLock"})
    void recursiveReentryNeverWaitsOnItself(String name) {
        var result = analyze(name, Map.of(0, 0), NO_DEADLOCK_WITHIN_BOUNDS);
        assertEquals(1, result.graph().threadCount());
        // Three nested visits count as one interval from first acquisition to final release.
        assertEquals(List.of(REQUIRE, RELEASE, EXIT), trace(result, 0));
        var take = events(result, 0, REQUIRE).get(0);
        var drop = events(result, 0, RELEASE).get(0);
        assertEquals(1, take.site().calls().size());
        assertEquals(take.site().calls(), drop.site().calls());
        assertEquals(take.arg().value(), drop.arg().value());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RecursiveMonitor", "RecursiveLock"})
    void returningFromInnerCallsLeavesTheOuterLockHeld(String name) {
        var result = analyze(name, Map.of(), DEADLOCK);
        assertEquals(List.of(17), result.witness().inputs());
        assertEquals(List.of(REQUIRE, CREATE, JOIN, RELEASE, EXIT), trace(result, 0));
        assertEquals(List.of(REQUIRE, RELEASE, EXIT), trace(result, 1));
        assertEquals(2, result.waits().size());
        var waiting = result.waits().stream().filter(w -> w.request().kind() == REQUIRE).findFirst().orElseThrow();
        var held = events(result, 0, REQUIRE).get(0);
        assertEquals(1, waiting.request().tid());
        assertEquals(0, waiting.owner());
        assertEquals(held.arg().value(), waiting.request().arg());
        assertEquals(held.site(), waiting.acquisition().site());
        assertTrue(result.witness().prefix().contains(waiting.acquisition()));
        assertTrue(result.waits().stream().anyMatch(w -> w.request().kind() == JOIN
                && w.request().tid() == 0 && w.owner() == 1));
    }

    @ParameterizedTest
    @ValueSource(strings = {"RecursiveMonitor", "RecursiveLock"})
    void joiningAfterTheOutermostReleaseBreaksTheCycle(String name) {
        var result = analyze(name, Map.of(0, 1), NO_DEADLOCK_WITHIN_BOUNDS);
        assertEquals(List.of(REQUIRE, CREATE, RELEASE, JOIN, EXIT), trace(result, 0));
        assertEquals(List.of(REQUIRE, RELEASE, EXIT), trace(result, 1));
        assertEquals(events(result, 0, RELEASE).get(0).arg().value(), events(result, 1, REQUIRE).get(0).arg().value());
    }

    @Test
    void callsIterationsThreadsAndObjectIdentitiesAreIndependent() {
        var result = analyze("RepeatedSite", Map.of(), NO_DEADLOCK_WITHIN_BOUNDS);
        assertEquals(3, result.graph().threadCount());
        var launches = events(result, 0, CREATE);
        assertEquals(List.of(1, 2), launches.stream().map(e -> e.arg().value()).toList());
        sameInstruction(launches.get(0).site(), launches.get(1).site());
        assertNotEquals(launches.get(0).site().calls(), launches.get(1).site().calls());

        var left = events(result, 1, REQUIRE);
        var right = events(result, 2, REQUIRE);
        for (var visits : List.of(left, right)) {
            assertEquals(4, visits.size());
            for (var visit : visits) {
                sameInstruction(left.get(0).site(), visit.site());
                assertEquals(2, visit.site().calls().size());
            }
            var calls = visits.stream().map(e -> e.site().calls()).toList();
            assertEquals(3, calls.stream().map(c -> c.get(0)).distinct().count());
            assertEquals(1, calls.stream().map(c -> c.get(1)).distinct().count());
            assertEquals(calls.get(2), calls.get(3));
            assertEquals(List.of(0, 0, 1, 2), visits.stream().map(e -> e.site().iteration()).toList());
            assertEquals(visits.get(0).arg().value(), visits.get(1).arg().value());
        }
        assertEquals(left.stream().map(Event::site).toList(), right.stream().map(Event::site).toList());
        assertEquals(left.get(0).arg().value(), right.get(0).arg().value());
        // One shared object and four fresh instances, all allocated by fresh().
        assertEquals(5, Stream.concat(left.stream(), right.stream()).map(e -> e.arg().value()).distinct().count());
    }

    @Test
    void oppositeOrdersAtOneRecursiveSiteHaveDifferentAcquisitionContexts() {
        var result = analyze("RecursiveOrder", Map.of(), DEADLOCK);
        assertEquals(List.of(1), result.witness().inputs());
        assertEquals(2, result.waits().size());
        for (var wait : result.waits()) {
            var outer = wait.acquisition();
            var inner = wait.request();
            sameInstruction(outer.site(), inner.site());
            assertEquals(1, outer.site().calls().size());
            assertEquals(2, inner.site().calls().size());
            assertEquals(outer.site().calls().get(0), inner.site().calls().get(0));
            assertNotEquals(inner.tid(), outer.tid());
            assertEquals(inner.arg(), outer.arg());
            assertNotEquals(inner.arg(), events(result, inner.tid(), REQUIRE).get(0).arg().value());
        }
        var ordered = analyze("RecursiveOrder", Map.of(0, 0), NO_DEADLOCK_WITHIN_BOUNDS);
        assertEquals(events(ordered, 1, REQUIRE).stream().map(e -> e.arg().value()).toList(),
                events(ordered, 2, REQUIRE).stream().map(e -> e.arg().value()).toList());
    }
}
