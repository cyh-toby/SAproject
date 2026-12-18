package deadlock.smt;

import deadlock.model.Bounds;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.SharedGraph;
import deadlock.model.SourceSite;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class SolverBatchTest {
    // A self-join always has a solution with the caller's fixed argument.
    private static final List<EventGraph.Input> INPUT = List.of(new EventGraph.Input("x", false));
    private static final EventGraph GRAPH = new EventGraph(INPUT, List.of(
            new Event(0, 0, Event.Kind.JOIN, new SourceSite("main", 0, 1, List.of(), 0),
                    Expr.ONE, Expr.ZERO, false, "")), 1, List.of(), true);
    private static final Program.JavaExpansion ENTRY = new Program.JavaExpansion(INPUT, Expr.ONE,
            (bounds, fixed, seed) -> new Program.JavaPath(GRAPH, Expr.ONE),
            (bounds, fixed, check) -> new SharedGraph(GRAPH, 0, Map.of(), Map.of(), 0, 0));

    private static void verify(int value) throws Exception {
        var fixed = Map.of(0, value);
        var result = value % 2 == 0
                ? SmtEncoder.solveShared(ENTRY, Bounds.DEFAULT, 5000, fixed).result()
                : SmtEncoder.solveJava(ENTRY, Bounds.DEFAULT, 0, fixed).result();
        assertNotNull(result.candidate(), result.unknownReason());
        assertEquals(List.of(value), result.candidate().inputs());
        assertEquals(1, result.candidate().cycle().size());
    }

    @Test
    void fixedConstraintsAndModelsArePrivateAcrossModesAndThreads() throws Exception {
        try (var batch = SolverBatch.open()) {
            for (int i = 0; i < 20; i++) verify(i);
            try (var nested = SolverBatch.open()) {
                verify(138);
            }
            verify(29);
        }
        var pool = Executors.newFixedThreadPool(2);
        try {
            var jobs = List.of(-1, 1).stream().map(sign -> pool.submit(() -> {
                try (var batch = SolverBatch.open()) {
                    for (int i = 0; i < 5; i++) verify(sign * (100 + i));
                }
                return null;
            })).toList();
            for (var job : jobs) job.get(20, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        verify(-5);
    }

    @Test
    void timeoutAndFailedQueryCannotPoisonTheNextAnalysis() throws Exception {
        var slow = new Program.JavaExpansion(INPUT, Expr.ONE, null, (bounds, fixed, check) -> {
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < end) {
                java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
                check.run();
            }
            throw new AssertionError("Missed timeout");
        });
        try (var batch = SolverBatch.open()) {
            verify(23);
            assertThrows(InterruptedException.class,
                    () -> SmtEncoder.solveShared(slow, Bounds.DEFAULT, 10, Map.of()));
            verify(42);
            assertThrows(IllegalArgumentException.class,
                    () -> SmtEncoder.solveJava(ENTRY, Bounds.DEFAULT, 1000, Map.of(1, 8)));
            verify(-98);
        }
        verify(73);
    }
}
