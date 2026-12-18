package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Event;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated("Tai-e uses a global World")
class WaitSemanticsTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var source = Files.writeString(classes.resolve("WaitCases.java"), """
                package waitcases;

                class InvalidOwner {
                    public static void main(int op) throws InterruptedException {
                        Object g = new Object();
                        synchronized (g) { g.notifyAll(); }
                        if (op == 0) g.wait();
                        if (op == 1) g.notify();
                        if (op == 2) g.notifyAll();
                    }
                }
                class Timeout {
                    public static void main(int ns) throws InterruptedException {
                        Object g = new Object();
                        synchronized (g) {
                            if (ns == -1) g.wait(1L);
                            else g.wait(0L, ns);
                        }
                    }
                }
                class RunnableChild {
                    public static void main(int op) throws InterruptedException {
                        Object g = new Object();
                        new Thread(() -> {
                            if (op == 0) {
                                while (true) { synchronized (g) { g.notifyAll(); } }
                            } else if (op == 1) {
                                g.notify();
                            }
                        }).start();
                        synchronized (g) { g.wait(); }
                    }
                }
                class SideEffects {
                    static int changes;
                    public static void main() throws InterruptedException {
                        Object g = new Object();
                        synchronized (g) {
                            while (changes == 0) { changes++; g.wait(); }
                        }
                    }
                }
                class ThreeRounds {
                    static final Object g = new Object();
                    static boolean ready;
                    static void once() throws InterruptedException {
                        Thread t = new Thread(() -> {
                            synchronized (g) { ready = true; g.notify(); }
                        });
                        synchronized (g) {
                            ready = false;
                            t.start();
                            while (!ready) g.wait();
                        }
                        t.join();
                    }
                    public static void main() throws InterruptedException {
                        once();
                        once();
                        once();
                        synchronized (g) { g.wait(); }
                    }
                }
                class ThreeSignals {
                    static boolean ready;
                    public static void main() throws InterruptedException {
                        Object g = new Object();
                        synchronized (g) {
                            new Thread(() -> {
                                synchronized (g) { g.notify(); }
                                synchronized (g) { g.notify(); }
                                synchronized (g) { ready = true; g.notifyAll(); }
                            }).start();
                            while (!ready) g.wait();
                        }
                    }
                }
                class Barging {
                    boolean ready;
                    public static void main(String[] args) throws InterruptedException {
                        int mode = Integer.parseInt(args[0]);
                        Barging gate = new Barging();
                        Thread producer = new Thread(() -> {
                            synchronized (gate) { gate.ready = true; gate.notify(); }
                        });
                        Thread competitor = new Thread(() -> {
                            synchronized (gate) {
                                if (mode == 91 && gate.ready) gate.ready = false;
                            }
                        });
                        synchronized (gate) {
                            producer.start();
                            competitor.start();
                            while (!gate.ready) gate.wait();
                        }
                    }
                }
                class AfterLoop {
                    public static void main() throws InterruptedException {
                        Object g = new Object();
                        for (int i = 0; i < 25; i++) {
                            synchronized (g) { g.notify(); }
                        }
                        synchronized (g) { g.wait(); }
                    }
                }
                class Published {
                    int value;
                    Published() { value = 1; }
                    public static void main(int x) throws InterruptedException {
                        Published g = new Published();
                        Thread t = new Thread(() -> {
                            synchronized (g) { g.value = x; g.notifyAll(); }
                        });
                        synchronized (g) {
                            t.start();
                            g.wait();
                            if (g.value == 17) g.wait();
                        }
                        t.join();
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-classpath", classes.toString(),
                "-d", classes.toString(), source.toString()));
    }

    private static Analyzer.Result query(String entry, int budget, Integer value, Analyzer.Status expected) {
        var program = TaiEFrontend.loadShared(classes, "waitcases." + entry, -1);
        var result = Analyzer.analyzeShared(program, new Bounds(4, budget, 3, 16),
                value == null ? Map.of() : Map.of(0, value), 10_000);
        assertEquals(expected, result.status(), result.reason());
        return result;
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2})
    void exitedMonitorIsNotOwned(int op) {
        var r = query("InvalidOwner", 0, op, UNKNOWN);
        assertTrue(r.reason().contains("without owning"), r.reason());
    }

    @Test
    void onlyTheIndefiniteOverloadsCanBlock() {
        query("Timeout", 0, 0, GLOBAL_BLOCKED);
        query("Timeout", 0, 1, UNKNOWN);
        query("Timeout", 0, -1, UNKNOWN);
        var r = query("Timeout", 0, null, GLOBAL_BLOCKED);
        assertEquals(0, r.witness().inputs().get(0));
    }

    @Test
    void boundsAndUnsupportedCodeAreNotBlockedThreads() {
        query("RunnableChild", 1, 0, NO_DEADLOCK_WITHIN_BOUNDS);
        query("RunnableChild", 1, 1, UNKNOWN);
        query("RunnableChild", 1, 2, GLOBAL_BLOCKED);
    }

    @Test
    void ordinaryLoopWithAStoreStillConsumesTheGlobalBudget() {
        query("SideEffects", 0, null, NO_DEADLOCK_WITHIN_BOUNDS);
        var r = query("SideEffects", 1, null, GLOBAL_BLOCKED);
        assertEquals(1, r.witness().prefix().stream().filter(s -> s.kind() == Event.Kind.ITER).count());
    }

    @Test
    void completedWaitLoopsMergeAcrossCalls() {
        var r = query("ThreeRounds", 0, null, GLOBAL_BLOCKED);
        assertEquals(1, r.shared().waitDepth());
        assertEquals(3, r.witness().wakeups().size());
        assertEquals(4, r.witness().prefix().stream().filter(s -> s.kind() == Event.Kind.WAIT).count());
    }

    @Test
    void checkAllReachableRetriesBeforeReturningANegative() {
        var r = query("ThreeSignals", 0, null, NO_DEADLOCK_WITHIN_BOUNDS);
        assertEquals(4, r.shared().waitDepth());
    }

    @Test
    void aThirdThreadMayTakeTheResourceAfterNotificationBeforeReacquisition() {
        var result = query("Barging", 0, null, GLOBAL_BLOCKED);
        var witness = result.witness();
        assertEquals(91, witness.inputs().get(0));
        assertEquals(1, witness.wakeups().size());
        assertEquals(2, witness.prefix().stream().filter(s -> s.kind() == Event.Kind.WAIT).count());
        var steps = witness.prefix();
        var notify = steps.stream().filter(s -> s.kind() == Event.Kind.NOTIFY).findFirst().orElseThrow();
        var take = steps.stream().filter(s -> s.kind() == Event.Kind.WRITE && s.tid() == 2)
                .findFirst().orElseThrow();
        var resume = steps.stream().filter(s -> s.kind() == Event.Kind.REACQUIRE).findFirst().orElseThrow();
        assertTrue(steps.indexOf(notify) < steps.indexOf(take));
        assertTrue(steps.indexOf(take) < steps.indexOf(resume));
        query("Barging", 0, 0, NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void earlyProbeCannotProveANegativeOrSaveNotifications() {
        query("AfterLoop", 24, null, NO_DEADLOCK_WITHIN_BOUNDS);
        var r = query("AfterLoop", 25, null, GLOBAL_BLOCKED);
        assertEquals(25, r.witness().prefix().stream().filter(s -> s.kind() == Event.Kind.NOTIFY).count());
        assertTrue(r.witness().wakeups().isEmpty());
    }

    @Test
    void aWorkerStoreInvalidatesPublishedScalarValues() {
        var r = query("Published", 0, null, GLOBAL_BLOCKED);
        assertEquals(17, r.witness().inputs().get(0));
        query("Published", 0, 1, NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void lightModeStillDoesNotModelMonitorWaits() {
        var p = TaiEFrontend.load(classes, "waitcases.Timeout");
        assertEquals(UNKNOWN, Analyzer.analyze(p, Bounds.DEFAULT, Map.of(0, 0), 10_000).status());
    }
}
