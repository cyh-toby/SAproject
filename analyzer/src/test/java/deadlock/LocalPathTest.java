package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Event;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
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
    void twoIndependentBranchesRequireOppositeInputs() {
        var p = TaiEFrontend.load(classes, "Pair");
        for (int x = 0; x <= 1; x++) {
            for (int y = 0; y <= 1; y++) {
                var result = Analyzer.analyze(p, DEFAULT, Map.of(0, x, 1, y), 5000);
                assertEquals(x == 1 && y == 0 ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS,
                        result.status(), result.reason());
            }
        }
        var result = Analyzer.analyze(p, DEFAULT);
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertEquals(List.of(1, 0), result.witness().inputs());
        assertEquals(2, result.waits().size());
    }

    @Test
    void oneBudgetStillCoversBothSelectedLocalTraces() {
        var p = TaiEFrontend.load(classes, "Budget");
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS,
                Analyzer.analyze(p, new Bounds(4, 5, 3, 16)).status());
        var result = Analyzer.analyze(p, new Bounds(4, 6, 3, 16));
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertTrue(result.witness().inputs().stream().allMatch(n -> n >= 3));
        assertEquals(6, result.witness().prefix().stream().filter(e -> e.kind() == Event.Kind.ITER).count());
    }

    @Test
    void aReaderCanObserveASiblingWriteWithoutCreatingACycle() {
        var p = TaiEFrontend.load(classes, "Changing");
        for (var fixed : List.of(Map.of(0, 4, 1, 0), Map.of(0, 0, 1, 6), Map.of(0, 4, 1, 6))) {
            var result = Analyzer.analyze(p, DEFAULT, fixed, 5000);
            assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        }
    }

    @Test
    void threadLimitCountsSimultaneouslySelectedChildren() {
        var p = TaiEFrontend.load(classes, "OptionalGrandchildren");
        var bounds = new Bounds(4, 7, 3, 4);
        for (var fixed : List.of(Map.of(0, 0, 1, 0), Map.of(0, 1, 1, 0), Map.of(0, 0, 1, 1))) {
            var result = Analyzer.analyze(p, bounds, fixed, 5000);
            assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        }
        assertEquals(UNKNOWN, Analyzer.analyze(p, bounds, Map.of(0, 1, 1, 1), 5000).status());
        var result = Analyzer.analyze(p, bounds);
        assertEquals(UNKNOWN, result.status(), result.reason());
        assertTrue(result.reason().contains("MAX_THREADS"), result.reason());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, Analyzer.analyze(p, DEFAULT).status());
    }

    @Test
    void tenThousandPairsShareOneGraph() {
        var p = TaiEFrontend.load(classes, "IndependentPaths");
        var result = Analyzer.analyze(p, DEFAULT, Map.of(), 30_000);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        assertEquals(3, result.graph().threadCount());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, Analyzer.analyze(p, DEFAULT, Map.of(0, 17), 15_000).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Exclusive", "MainTail", "Gap", "Changing", "Extra",
            "DifferentLaunches", "Allocation"})
    void resolvesGuardedStartsAndLockOrders(String name) {
        var program = TaiEFrontend.load(classes, name);
        var expected = switch (name) {
            case "Exclusive", "DifferentLaunches", "Changing" -> NO_DEADLOCK_WITHIN_BOUNDS;
            case "Gap" -> UNKNOWN;
            default -> DEADLOCK;
        };
        var result = Analyzer.analyze(program, DEFAULT, Map.of(), 10_000);
        assertEquals(expected, result.status(), result.reason());
        if (result.status() == DEADLOCK) {
            assertEquals(2, result.witness().cycle().size());
            if (name.equals("MainTail")) assertEquals(List.of(19, 27), result.witness().inputs());
            if (name.equals("Allocation")) assertEquals(List.of(1, 3), result.witness().inputs());
            if (name.equals("Extra")) assertEquals(List.of(1, 8), result.witness().inputs());
        }
    }
}
