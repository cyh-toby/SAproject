package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Candidate;
import deadlock.model.Program;
import deadlock.replay.InterleavingOracle;
import deadlock.replay.WitnessChecker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static deadlock.model.Bounds.DEFAULT;
import static deadlock.model.Event.Kind.CREATE;
import static deadlock.model.Event.Kind.REQUIRE;
import static org.junit.jupiter.api.Assertions.*;

class LocksTest {
    private static Program load(String method) {
        return TaiEFrontend.load(Path.of(System.getProperty("subjects.dir")),
                "<Locks: void " + method + "(int)>");
    }

    @ParameterizedTest
    @ValueSource(strings = {"l2Same", "l2Outer", "l3Disjoint", "l4Reacquire", "l5PriorLock",
            "l6ReleaseFirst", "g1Exclusive", "g2Release"})
    void excludesSpuriousCycles(String method) {
        var result = Analyzer.analyze(load(method), DEFAULT);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        assertNull(result.witness());
    }

    @ParameterizedTest
    @ValueSource(strings = {"l1Opposite", "l3Overlap", "l4Self", "l5NoPriorLock",
            "l6ReleaseLater", "g2Skip"})
    void recoversActualWaits(String method) {
        var result = Analyzer.analyze(load(method), DEFAULT);
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertEquals(method.equals("l4Self") ? 1 : 2, result.waits().size());
        for (var wait : result.waits()) {
            assertEquals(REQUIRE, wait.request().kind());
            assertEquals(wait.owner(), wait.acquisition().tid());
            assertEquals(wait.request().arg(), wait.acquisition().arg());
        }
        int x = result.witness().inputs().get(0);
        if (method.equals("l3Overlap")) assertTrue(x > 0 && x < 10);
        if (method.equals("g2Skip")) assertTrue(x > 0);
    }

    @Test
    void g3HasACycleEvenWithAnotherRunnableThread() {
        var program = load("g3Partial");
        var result = Analyzer.analyze(program, DEFAULT);
        assertEquals(DEADLOCK, result.status(), result.reason());
        var witness = result.witness();
        // Delay the first worker's entire schedule until after the cut. Its first
        // operation can still acquire the independent lock 3.
        int other = witness.prefix().stream().filter(s -> s.kind() == CREATE).findFirst().orElseThrow().arg();
        var prefix = witness.prefix().stream().filter(s -> s.tid() != other).toList();
        var partial = new Candidate(witness.inputs(), prefix, witness.cycle());
        assertEquals(2, WitnessChecker.check(program, DEFAULT, partial).size());
    }

    @ParameterizedTest
    @CsvSource({"l1Opposite,0", "l2Same,0", "l3Overlap,0", "l3Overlap,1",
            "l3Overlap,9", "l3Overlap,10", "l5PriorLock,0", "l6ReleaseLater,0",
            "g2Skip,-1", "g2Skip,1", "g2Release,1"})
    void matchesExhaustiveSchedulesAtFixedInputs(String method, int x) {
        var program = load(method);
        boolean possible = new InterleavingOracle(program, DEFAULT, List.of(x)).hasDeadlock();
        var result = Analyzer.analyze(program, DEFAULT, Map.of(0, x), 0);
        assertEquals(possible ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
    }
}
