package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate.Step;
import deadlock.model.Program;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Archived model for comparison with the Java implementation. */
@Tag("legacy-benchmark")
class GlobalBudgetTest extends BudgetAssertions {
    @BeforeAll
    void compile(@TempDir Path classes) throws IOException {
        var source = Files.writeString(classes.resolve("Budget.java"), """
                class Sync {
                    interface Target { void run(int x); }
                    static native int thread_create(Target entry, int arg);
                    static native void thread_join(int t);
                    static native void lock_require(int id);
                    static native void lock_release(int id);
                }
                class Budget {
                    static void spend(int n) {
                        int i = 0;
                        while (i < n) i++;
                    }
                    static void child(int n) {
                        spend(n);
                        Sync.lock_require(7);
                        Sync.lock_release(7);
                    }
                    static void mixed(int setup, int parent, int worker) {
                        Sync.thread_create(Budget::spend, 12);
                        int ready = Sync.thread_create(Budget::spend, setup);
                        spend(parent);
                        Sync.thread_join(ready);
                        Sync.lock_require(7);
                        int t = Sync.thread_create(Budget::child, worker);
                        spend(parent);
                        Sync.thread_join(t);
                        Sync.lock_release(7);
                    }
                    static void acquire(int n, int first, int second) {
                        Sync.lock_require(first);
                        spend(n);
                        Sync.lock_require(second);
                        Sync.lock_release(second);
                        Sync.lock_release(first);
                    }
                    static void forward(int n) { acquire(n, 1, 2); }
                    static void reverse(int n) { acquire(n, 2, 1); }
                    static void pair(int n, int mode) {
                        int first = Sync.thread_create(Budget::forward, n);
                        if (mode == 1) Sync.thread_join(first);
                        spend(1);
                        if (mode == 2) Sync.thread_create(Budget::forward, n);
                        else Sync.thread_create(Budget::reverse, n);
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-d", classes.toString(), source.toString()));
        mixed = TaiEFrontend.load(classes, "<Budget: void mixed(int,int,int)>");
        pair = TaiEFrontend.load(classes, "<Budget: void pair(int,int)>");
    }
}

/** Closed-form minimum prefix costs, independent of the extracted CFG and solver. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class BudgetAssertions {
    Program mixed;
    Program pair;

    private static long iterations(List<Step> prefix, int tid) {
        return prefix.stream().filter(s -> s.tid() == tid && s.kind() == ITER).count();
    }

    @ParameterizedTest
    @CsvSource({
            "0,0,0,0",
            "2,0,1,2", "2,0,1,3",
            "0,1,2,3", "0,1,2,4",
            "1,1,2,4", "1,1,2,5",
            "1,2,1,5", "1,2,1,6"
    })
    void joinedWorkStillCountsButAnUnrelatedThreadCanStayIdle(int setup, int parent, int worker, int budget) {
        // The first join requires setup to finish. The pending second join and
        // lock require both parent calls and the child's loop, but no background work.
        int minimum = setup + 2 * parent + worker;
        var result = Analyzer.analyze(mixed, new Bounds(4, budget, 3, 16),
                Map.of(0, setup, 1, parent, 2, worker), 5_000);
        assertEquals(budget >= minimum ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS,
                result.status(), result.reason());
        if (budget != minimum) return;

        var prefix = result.witness().prefix();
        var children = prefix.stream().filter(s -> s.kind() == CREATE).map(Step::arg).toList();
        assertEquals(3, children.size());
        assertEquals(2 * parent, iterations(prefix, 0));
        assertEquals(0, iterations(prefix, children.get(0)));
        assertEquals(setup, iterations(prefix, children.get(1)));
        assertEquals(worker, iterations(prefix, children.get(2)));
        assertTrue(prefix.stream().anyMatch(s -> s.kind() == EXIT && s.tid() == children.get(1)));
        assertTrue(prefix.stream().anyMatch(s -> s.kind() == JOIN && s.arg() == children.get(1)));
        var cycle = result.witness().cycle();
        assertEquals(2, cycle.size());
        assertTrue(cycle.stream().anyMatch(s -> s.kind() == JOIN && s.arg() == children.get(2)));
        int gate = prefix.stream().filter(s -> s.kind() == REQUIRE && s.tid() == 0)
                .findFirst().orElseThrow().arg();
        assertTrue(cycle.stream().anyMatch(s -> s.kind() == REQUIRE && s.arg() == gate && s.tid() == children.get(2)));
    }

    @ParameterizedTest
    @CsvSource({
            "0,0,0", "0,0,1",
            "1,0,2", "1,0,3",
            "2,0,4", "2,0,5",
            "3,0,6", "3,0,7",
            "0,1,1", "2,1,5",
            "0,2,1", "2,2,5"
    })
    void oppositeOrdersNeedBothWorkersAtTheirSecondRequest(int n, int mode, int budget) {
        // One iteration to reach the second spawn, n per worker between locks.
        // Serializing the workers or using the same order eliminates the cycle.
        int minimum = 1 + 2 * n;
        boolean possible = mode == 0 && budget >= minimum;
        var result = Analyzer.analyze(pair, new Bounds(4, budget, 3, 16), Map.of(0, n, 1, mode), 5_000);
        assertEquals(possible ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        if (!possible) return;

        var witness = result.witness();
        assertEquals(1, iterations(witness.prefix(), 0));
        assertEquals(2, witness.cycle().size());
        for (Step request : witness.cycle()) {
            assertEquals(REQUIRE, request.kind());
            assertEquals(n, iterations(witness.prefix(), request.tid()));
        }
    }
}
