package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Program;
import deadlock.replay.InterleavingOracle;
import deadlock.report.Report;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Bounds.DEFAULT;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class AnalyzerTest {
    private static final Path CLASSES = Path.of(System.getProperty("subjects.dir"));
    private static final Bounds FOUR_ITERATIONS = new Bounds(4, 4, 3, 16);

    private static Program program(String method) {
        return TaiEFrontend.load(CLASSES, "<Scenarios: void " + method + "(int)>");
    }

    private static Analyzer.Result fixed(String name, int x, Bounds bounds) {
        return Analyzer.analyze(program(name), bounds, Map.of(0, x), 10_000);
    }

    @Test
    void j1HasAReplayableMixedCycleOnlyForPositiveInput() {
        var demo = TaiEFrontend.load(CLASSES, "<Demo: void main(int)>");
        var result = Analyzer.analyze(demo, DEFAULT);
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertTrue(result.witness().inputs().get(0) > 0);
        assertEquals(List.of(JOIN, REQUIRE), result.waits().stream().map(w -> w.request().kind()).toList());
        assertEquals(result.witness().prefix().get(0), result.waits().get(1).acquisition());
        for (int x : List.of(0, -1, Integer.MIN_VALUE)) {
            assertEquals(NO_DEADLOCK_WITHIN_BOUNDS,
                    Analyzer.analyze(demo, DEFAULT, Map.of(0, x), 0).status());
        }
        var bytes = new ByteArrayOutputStream();
        Report.print(new PrintStream(bytes), demo.entry(), DEFAULT, Map.of(), result);
        for (String detail : List.of("replay OK", "MAX_THREADS=16", "MAX_TOTAL_LOOP_ITERATIONS=7",
                "T0 --join--> T1 --lock 1--> T0", "worker(int)", "acquired at")) {
            assertTrue(bytes.toString().contains(detail), bytes::toString);
        }
    }

    @ParameterizedTest(name = "{0}({1}) deadlock={2}")
    @CsvSource({
            "serialize,1,false", "serialize,0,true",                  // J2
            "combined,1,true", "combined,2,false",                   // B1
            "sequential,2,true", "sequential,3,false",               // B2
            "nested,1,true", "nested,2,false",
            "depth,0,true", "depth,1,false", "repeated,23,true",     // B3
            "cutWhileHolding,0,false", "cutWhileHolding,1,true",     // B4
            "tree,3,true", "tree,4,false", "createTwice,0,true",     // B5
            "guardedHandle,1,true", "guardedHandle,0,false",
            "breaking,3,true", "breaking,4,false",
            "postTest,4,true", "postTest,5,false",
            "recurse,4,true", "recurse,5,false",
            "shortLoop,0,true", "shortLoop,1,false"
    })
    void boundsAndControlFlow(String name, int x, boolean possible) {
        var result = fixed(name, x, FOUR_ITERATIONS);
        assertEquals(possible ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        if (possible) assertEquals(List.of(x), result.witness().inputs());
        if (name.equals("createTwice")) {
            assertEquals(3, result.graph().threadCount());
            assertEquals(2, result.witness().cycle().size());
        }
    }

    @ParameterizedTest
    @CsvSource({"combined,4", "sequential,5", "breaking,6", "postTest,7"})
    void defaultAllowsSevenEntriesButNotEight(String name, int x) {
        var exact = fixed(name, x, DEFAULT);
        assertEquals(DEADLOCK, exact.status(), exact.reason());
        assertEquals(7, exact.witness().prefix().stream().filter(s -> s.kind() == ITER).count());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, fixed(name, x + 1, DEFAULT).status());
    }

    @ParameterizedTest
    @CsvSource({"combined,1", "combined,2", "nested,1", "depth,1", "cutWhileHolding,0",
            "tree,3", "createTwice,0", "serialize,1", "guardedHandle,1"})
    void matchesConcreteInterleavings(String name, int x) {
        var oracle = new InterleavingOracle(program(name), DEFAULT, List.of(x));
        assertEquals(oracle.hasDeadlock() ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS,
                fixed(name, x, DEFAULT).status());
    }

    @Test
    void onlyGlobalLoopBudgetChanges() {
        var small = fixed("combined", 2, FOUR_ITERATIONS);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, small.status());
        assertEquals(5, small.graph().events().stream().filter(e -> e.kind() == ITER).count());
        var larger = fixed("combined", 2, new Bounds(4, 5, 3, 16));
        assertEquals(DEADLOCK, larger.status(), larger.reason());
        assertEquals(5, larger.witness().prefix().stream().filter(s -> s.kind() == ITER).count());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, fixed("postTest", 0, new Bounds(4, 0, 3, 16)).status());
    }

    @Test
    void boundCutsAreDistinctFromGenerationGaps() {
        var small = new Bounds(4, 4, 3, 2);
        var result = Analyzer.analyze(program("exclusive"), small);
        assertEquals(UNKNOWN, result.status());
        assertTrue(result.reason().contains("MAX_THREADS"), result.reason());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, Analyzer.analyze(program("exclusive"), DEFAULT).status());
        assertEquals(DEADLOCK, Analyzer.analyze(program("unreachableCreation"), small).status());
        var merged = Analyzer.analyze(program("afterManyExits"), small);
        assertEquals(DEADLOCK, merged.status(), merged.reason());
        assertEquals(4, merged.witness().inputs().get(0));
        assertEquals(2, merged.graph().threadCount());
        assertEquals(UNKNOWN, fixed("createTwice", 0, small).status());
        for (var cut : List.of(fixed("tree", 4, DEFAULT), fixed("depth", 1, DEFAULT),
                fixed("sequential", 6, DEFAULT))) {
            assertTrue(cut.graph().events().stream().anyMatch(e -> e.kind() == CUT && !e.unknown()));
        }
    }

    @Test
    void bindsBooleanAndIntInputsIndependently() {
        var p = TaiEFrontend.load(CLASSES, "<Scenarios: void multi(boolean,int)>");
        var result = Analyzer.analyze(p, DEFAULT);
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertEquals(List.of(1, Integer.MIN_VALUE), result.witness().inputs());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, Analyzer.analyze(p, DEFAULT, Map.of(0, 0), 0).status());
        assertEquals(UNKNOWN, Analyzer.analyze(p, DEFAULT, Map.of(0, 2), 0).status());
    }

    @Test
    void unsupportedBehaviorOnlyAffectsRelevantPrefixes() {
        assertEquals(DEADLOCK, Analyzer.analyze(program("oneBadBranch"), DEFAULT).status());
        assertEquals(UNKNOWN, fixed("oneBadBranch", -1, DEFAULT).status());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, fixed("oneBadBranch", 0, DEFAULT).status());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, fixed("divideByZero", -1, DEFAULT).status());
    }

    @Test
    void stripsTheJoiningTailFromAThreeThreadRing() {
        var result = Analyzer.analyze(program("ringWithTail"), DEFAULT);
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertEquals(3, result.waits().size());
        assertTrue(result.waits().stream().allMatch(w -> w.request().tid() != 0
                && w.request().kind() == REQUIRE));
    }

    @Test
    void tracksAHandlePassedIntoAnotherThread() {
        var result = Analyzer.analyze(program("passHandle"), DEFAULT);
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertEquals(3, result.waits().size());
        assertEquals(2, result.waits().stream().filter(w -> w.request().kind() == JOIN).count());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, fixed("passHandle", 0, DEFAULT).status());
    }

    @Test
    void missingEntryIsRejectedBeforeExpansion() {
        var error = assertThrows(IllegalArgumentException.class, () -> program("missing"));
        assertTrue(error.getMessage().contains("<Scenarios: void missing(int)>"));
        var result = Analyzer.analyze(new Program("<Scenarios: void missing(int)>", Map.of()), DEFAULT);
        assertEquals(UNKNOWN, result.status());
        assertFalse(result.reason().isBlank());
        assertNull(result.witness());
    }

    @ParameterizedTest
    @ValueSource(strings = {"mutable", "invalidJoin", "invalidRelease", "divideByZero"})
    void refusesToProveSafetyWithCoverageGaps(String name) {
        var result = Analyzer.analyze(program(name), DEFAULT);
        assertEquals(UNKNOWN, result.status());
        assertFalse(result.reason().isBlank());
        assertNull(result.witness());
    }

    @ParameterizedTest
    @ValueSource(strings = {"alias", "exitsHolding", "joinAfterRelease"})
    void excludesUnrealizableCycles(String name) {
        var result = Analyzer.analyze(program(name), DEFAULT);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
    }

    @ParameterizedTest
    @ValueSource(strings = {"capture", "guardedHandle", "overflow", "division", "shortCircuit",
            "selectEntry", "unsupportedAfterRing"})
    void preservesInputCorrelationsAndValidPrefixes(String name) {
        var result = Analyzer.analyze(program(name), DEFAULT);
        assertEquals(DEADLOCK, result.status(), result.reason());
        int x = result.witness().inputs().get(0);
        if (name.equals("overflow")) assertEquals(Integer.MAX_VALUE, x);
        if (name.equals("division")) assertEquals(-3, x);
        if (name.equals("selectEntry")) assertTrue(x <= 0);
        if (name.equals("shortCircuit")) {
            assertEquals(0, x);
            assertEquals(3, result.waits().get(0).request().arg());
        }
        if (name.equals("guardedHandle")) {
            assertTrue(x > 0);
            assertEquals(1, result.graph().events().stream().filter(e -> e.kind() == JOIN).count());
        }
    }
}
