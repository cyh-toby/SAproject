package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.ThreadPaths;
import deadlock.replay.JavaReplay;
import deadlock.smt.SmtEncoder;
import org.junit.jupiter.api.BeforeAll;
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

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Bounds.DEFAULT;
import static org.junit.jupiter.api.Assertions.*;

class LocalPathTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var independent = Path.of(System.getProperty("benchmarks.dir"), "paths", "IndependentPaths.java");
        var file = Files.writeString(classes.resolve("Cases.java"), """
                class Pair {
                    public static void main(boolean x, boolean y) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> { if (x) synchronized (a) { synchronized (b) {} } }).start();
                        new Thread(() -> { if (!y) synchronized (b) { synchronized (a) {} } }).start();
                    }
                }
                class Exclusive {
                    public static void main(int x, int y) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> { if (x > 0 && y != 1) synchronized (a) { synchronized (b) {} } }).start();
                        new Thread(() -> { if (x <= 0 && y != 2) synchronized (b) { synchronized (a) {} } }).start();
                    }
                }
                class MainTail {
                    public static void main(int x, int y) throws InterruptedException {
                        Object lock = new Object();
                        Thread child = new Thread(() -> { if (y == 27) synchronized (lock) {} });
                        child.start();
                        if (x == 19) synchronized (lock) { child.join(); }
                    }
                }
                class Gap {
                    public static void main(int x, int y) {
                        Object lock = new Object();
                        new Thread(() -> { if (x == 13) System.nanoTime(); }).start();
                        new Thread(() -> { if (y == 22) synchronized (lock) {} }).start();
                    }
                }
                class Changing {
                    static volatile boolean ready;
                    public static void main(int x, int y) {
                        ready = false;
                        Object lock = new Object();
                        new Thread(() -> { if (x == 4 && ready) synchronized (lock) {} }).start();
                        new Thread(() -> { if (y == 6) ready = true; }).start();
                    }
                }
                class Extra {
                    public static void main(int x, int y) {
                        Object a = new Object(), b = new Object();
                        Thread extra = new Thread(() -> { synchronized (b) { synchronized (a) {} } });
                        new Thread(() -> { if (x == 1) synchronized (a) { synchronized (b) {} } }).start();
                        new Thread(() -> { if (y == 1) synchronized (b) {} }).start();
                        if (y == 8) extra.start();
                    }
                }
                class OptionalGrandchildren {
                    public static void main(int x, int y) {
                        new Thread(() -> { if (x == 1) new Thread(() -> {}).start(); }).start();
                        new Thread(() -> { if (y == 1) new Thread(() -> {}).start(); }).start();
                    }
                }
                class Budget {
                    static void worker(int n, Object a, Object b) {
                        if (n < 3) return;
                        for (int i = 0; i < 3; i++) n--;
                        synchronized (a) { synchronized (b) {} }
                    }
                    public static void main(int x, int y) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> worker(x, a, b)).start();
                        new Thread(() -> worker(y, b, a)).start();
                    }
                }
                class DifferentLaunches {
                    public static void main(int x, int y) {
                        Object a = new Object(), b = new Object();
                        Object other = x == 9 ? b : a;
                        Object last = x == 9 ? a : b;
                        new Thread(() -> { if (y == 5) synchronized (other) { synchronized (last) {} } }).start();
                        new Thread(() -> { if (x == 9) synchronized (b) { synchronized (a) {} } }).start();
                    }
                }
                class Allocation {
                    public static void main(int x, int y) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> { if (x == 1) synchronized (new Object()) {} }).start();
                        new Thread(() -> { if (y == 3) synchronized (a) { synchronized (b) {} } }).start();
                        new Thread(() -> { if (x == 1) synchronized (b) { synchronized (a) {} } }).start();
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-g",
                "--release", "17", "-d", classes.toString(), file.toString(), independent.toString()));
    }

    @Test
    void twoSafeSeedsCoverAnUnseenDeadlockingPair() throws Exception {
        var p = TaiEFrontend.load(classes, "Pair").javaExpansion();
        var builder = (Program.LocalTraceBuilder) p.builder();
        var cache = new ThreadPaths();
        for (int i = 0; i < 2; i++) {
            var path = builder.build(DEFAULT, Map.of(), List.of(i, i), cache);
            assertNull(SmtEncoder.solve(path.graph(), DEFAULT, 5000).candidate());
        }
        assertEquals(2, cache.samples());
        var combined = cache.merged();
        var witness = SmtEncoder.solve(combined.graph(), DEFAULT, 5000).candidate();
        assertNotNull(witness);
        assertEquals(List.of(1, 0), witness.inputs());
        assertEquals(1, combined.guard().evaluate(witness.inputs(), new IdentityHashMap<>()));
        var replay = builder.build(DEFAULT, Map.of(0, 1, 1, 0), witness.inputs());
        assertEquals(2, JavaReplay.check(replay.graph(), DEFAULT, witness).size());
    }

    @Test
    void oneBudgetStillCoversBothSelectedLocalTraces() {
        var p = TaiEFrontend.load(classes, "Budget");
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS,
                Analyzer.analyze(p, new Bounds(4, 5, 3, 16)).status());
        var result = Analyzer.analyze(p, new Bounds(4, 6, 3, 16));
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertTrue(result.witness().inputs().stream().allMatch(n -> n >= 3));
        assertTrue(result.graph().events().stream().allMatch(e -> e.guard() == Expr.ONE));
    }

    @Test
    void newWriterGuardsTheEarlierReadersDecision() {
        var p = TaiEFrontend.load(classes, "Changing").javaExpansion();
        var builder = (Program.LocalTraceBuilder) p.builder();
        var paths = new ThreadPaths();
        builder.build(DEFAULT, Map.of(), List.of(4, 0), paths);
        assertEquals(1, paths.samples());
        // Neither seed has interference. The unseen combination (4,6) does.
        assertNotNull(builder.build(DEFAULT, Map.of(), List.of(0, 6), paths));
        assertEquals(2, paths.samples());
        var cut = paths.merged().graph().events().stream().filter(e -> e.unknown()
                && e.reason().contains("decision depends")).findFirst().orElseThrow();
        assertEquals(1, cut.guard().evaluate(List.of(4, 6), new IdentityHashMap<>()));
        assertEquals(0, cut.guard().evaluate(List.of(4, 0), new IdentityHashMap<>()));
        assertNotNull(builder.build(DEFAULT, Map.of(), List.of(4, 6)).beforeWrites());
    }

    @Test
    void threadLimitCountsSimultaneouslySelectedChildren() {
        var p = TaiEFrontend.load(classes, "OptionalGrandchildren");
        var builder = (Program.LocalTraceBuilder) p.javaExpansion().builder();
        var paths = new ThreadPaths();
        var bounds = new Bounds(4, 7, 3, 4);
        builder.build(bounds, Map.of(), List.of(1, 0), paths);
        builder.build(bounds, Map.of(), List.of(0, 1), paths);
        var region = paths.merged().guard();
        for (var input : List.of(List.of(0, 1), List.of(1, 0), List.of(0, 0))) {
            assertEquals(1, region.evaluate(input, new IdentityHashMap<>()));
        }
        assertEquals(0, region.evaluate(List.of(1, 1), new IdentityHashMap<>()));
        var result = Analyzer.analyze(p, bounds);
        assertEquals(UNKNOWN, result.status(), result.reason());
        assertTrue(result.reason().contains("MAX_THREADS"), result.reason());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, Analyzer.analyze(p, DEFAULT).status());
    }

    @Test
    void tenThousandPairsFitInsideTheSeedBudget() {
        var p = TaiEFrontend.load(classes, "IndependentPaths");
        var result = Analyzer.analyze(p, DEFAULT, Map.of(), 30_000);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        assertTrue(result.javaPaths() >= 100 && result.javaPaths() <= 199, result::toString);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, Analyzer.analyze(p, DEFAULT, Map.of(0, 17), 15_000).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Pair", "Exclusive", "MainTail", "Gap", "Changing", "Extra",
            "DifferentLaunches", "Allocation"})
    void matchesUncachedJointEnumeration(String name) {
        var program = TaiEFrontend.load(classes, name);
        var p = program.javaExpansion();
        // The ordinary three-argument builder forces the previous whole-program algorithm.
        var reference = new Program(program.entry(), Map.of(),
                new Program.JavaExpansion(p.inputs(), p.domain(), p.builder()::build));
        var expected = switch (name) {
            case "Exclusive", "DifferentLaunches" -> NO_DEADLOCK_WITHIN_BOUNDS;
            case "Gap", "Changing" -> UNKNOWN;
            default -> DEADLOCK;
        };
        var result = Analyzer.analyze(program, DEFAULT, Map.of(), 10_000);
        assertEquals(expected, result.status(), result.reason());
        assertEquals(expected, Analyzer.analyze(reference, DEFAULT, Map.of(), 10_000).status());
        if (result.status() == DEADLOCK) {
            assertEquals(2, result.witness().cycle().size());
            if (name.equals("MainTail")) assertEquals(List.of(19, 27), result.witness().inputs());
            if (name.equals("Extra")) assertEquals(List.of(1, 8), result.witness().inputs());
        }
    }
}
