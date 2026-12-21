package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate.Step;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Analyze unmodified javac output. No application classes are loaded or executed by the test JVM. */
class JavaProgramTest {
    @TempDir
    static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var source = Files.writeString(classes.resolve("Cases.java"), """
                package plain;
                class Locks {
                    static Object fresh() { return new Object(); }
                    static void pair(Object first, Object second) {
                        synchronized (first) {
                            synchronized (second) {}
                        }
                    }
                }
                class LambdaRing {
                    public static void main(String[] args) {
                        Object a = Locks.fresh();
                        Object b = Locks.fresh();
                        new Thread(() -> Locks.pair(a, b)).start();
                        new Thread(() -> Locks.pair(b, a)).start();
                    }
                }
                class Serialized {
                    public static void main(String[] args) throws InterruptedException {
                        Object a = new Object(), b = new Object();
                        Thread first = new Thread(() -> Locks.pair(a, b));
                        first.start();
                        first.join();
                        new Thread(() -> Locks.pair(b, a)).start();
                    }
                }
                class Anonymous {
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        Thread worker = new Thread() {
                            @Override public void run() {
                                synchronized (gate) {}
                            }
                        };
                        synchronized (gate) {
                            worker.start();
                            worker.join();
                        }
                    }
                }
                class Worker extends Thread {
                    private final Object gate;
                    Worker(Object gate) { this.gate = gate; }
                    @Override public void run() {
                        synchronized (gate) {}
                    }
                }
                class OuterStillHeld {
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        Worker worker = new Worker(gate);
                        synchronized (gate) {
                            synchronized (gate) {}
                            worker.start();
                            worker.join();
                        }
                    }
                }
                class Released {
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        Worker worker = new Worker(gate);
                        synchronized (gate) {
                            synchronized (gate) { worker.start(); }
                        }
                        worker.join();
                    }
                }
                class SeparateObjects {
                    public static void main(String[] args) throws InterruptedException {
                        Object a = Locks.fresh();
                        Object b = Locks.fresh();
                        Worker worker = new Worker(b);
                        synchronized (a) {
                            worker.start();
                            worker.join();
                        }
                    }
                }
                class Inline {
                    public static void main(String[] args) {
                        Object gate = new Object();
                        new Worker(gate).run();
                    }
                }
                class Service {
                    synchronized void visit() {}
                    public static void main(String[] args) throws InterruptedException {
                        Service service = new Service();
                        Thread t = new Thread(() -> service.visit());
                        synchronized (service) {
                            t.start();
                            t.join();
                        }
                    }
                }
                class ClassLock {
                    static synchronized void visit() {}
                    public static void main(String[] args) throws InterruptedException {
                        Thread t = new Thread(ClassLock::visit);
                        synchronized (ClassLock.class) {
                            t.start();
                            t.join();
                        }
                    }
                }
                class SelfJoin {
                    public static void main(String[] args) throws InterruptedException {
                        Thread.currentThread().join();
                    }
                }
                class SharedFlag {
                    static volatile boolean ready;
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        Thread t = new Thread(() -> {
                            if (ready) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            t.start();
                            ready = true;
                            t.join();
                        }
                    }
                }
                class Waiting {
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        synchronized (gate) { gate.wait(); }
                    }
                }
                class Published {
                    static final Object gate = new Object();
                    static int flag;
                    public static void main(String[] args) throws Exception {
                        flag = 1;
                        Thread[] a = {new Thread(() -> { if (flag == 1) synchronized (gate) {} })};
                        synchronized (gate) {
                            for (int i = 0; i < a.length; ++i) a[i].start();
                            a[0].join();
                        }
                    }
                }
                class DifferentLocks {
                    public static void main(String[] args) throws Exception {
                        var lock = new java.util.concurrent.locks.ReentrantLock();
                        Thread t = new Thread(() -> { lock.lock(); lock.unlock(); });
                        synchronized (lock) {
                            t.start();
                            t.join();
                        }
                    }
                }
                class Base {
                    private void hidden() throws Exception { Thread.currentThread().join(); }
                    void visit() throws Exception { hidden(); }
                }
                class Derived extends Base {
                    public void hidden() {}
                    public static void main(String[] args) throws Exception { new Derived().visit(); }
                }
                class DirectAfterJoin {
                    public static void main(String[] args) throws Exception {
                        Thread t = new Thread(() -> {});
                        t.start();
                        t.join();
                        t.run();
                    }
                }
                class BadName {
                    public static void main(String[] args) throws Exception {
                        new Thread((String)null);
                        Thread.currentThread().join();
                    }
                }
                class Timed {
                    public static void main(String[] args) throws Exception {
                        Thread.currentThread().join(10L);
                    }
                }
                class Printed {
                    public String toString() {
                        try { Thread.currentThread().join(); } catch (InterruptedException e) {}
                        return "done";
                    }
                    public static void main(String[] args) { System.out.println("callback " + new Printed()); }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "--release", "17", "-g", "-classpath", classes.toString(),
                "-d", classes.toString(), source.toString()));
    }

    private static Analyzer.Result analyze(String name) {
        var entry = "<plain." + name + ": void main(java.lang.String[])>";
        return Analyzer.analyze(TaiEFrontend.load(classes, entry), Bounds.DEFAULT, Map.of(), 5_000);
    }

    @ParameterizedTest
    @CsvSource({"LambdaRing,2,0", "Anonymous,2,1", "OuterStillHeld,2,1",
            "Service,2,1", "ClassLock,2,1", "SelfJoin,1,1", "SharedFlag,2,1", "Published,2,1", "Derived,1,1", "Printed,1,1"})
    void resolvesRealWaits(String name, int length, int joins) {
        var result = analyze(name);
        assertEquals(DEADLOCK, result.status(), result.reason());
        var witness = result.witness();
        assertEquals(length, witness.cycle().size());
        assertEquals(length, result.waits().size());
        assertEquals(joins, witness.cycle().stream().filter(s -> s.kind() == JOIN).count());
        var participants = new HashSet<Integer>();
        for (int i = 0; i < length; i++) {
            var wait = result.waits().get(i);
            Step step = witness.cycle().get(i);
            assertEquals(step, wait.request());
            assertTrue(participants.add(step.tid()));
            assertTrue(step.site().line() > 0, step::toString);
            assertEquals(witness.cycle().get((i + 1) % length).tid(), wait.owner());
            if (step.kind() == JOIN) {
                assertEquals(step.arg(), wait.owner());
                assertNull(wait.acquisition());
            } else {
                assertEquals(REQUIRE, step.kind());
                var held = wait.acquisition();
                assertNotNull(held);
                assertEquals(wait.owner(), held.tid());
                assertEquals(step.arg(), held.arg());
                assertTrue(held.site().line() > 0, held::toString);
                assertTrue(witness.prefix().contains(held));
            }
        }
        if (name.equals("SelfJoin")) assertEquals(0, witness.cycle().get(0).tid());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Serialized", "Released", "SeparateObjects", "DifferentLocks"})
    void excludesInfeasibleWaits(String name) {
        var result = analyze(name);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        assertNull(result.witness());
        assertTrue(result.graph().events().stream().anyMatch(e -> e.kind() == CREATE));
        assertTrue(result.graph().events().stream().anyMatch(e -> e.kind() == JOIN));
        assertTrue(result.graph().events().stream().anyMatch(e -> e.kind() == REQUIRE && e.tid() != 0));
    }

    @Test
    void directRunExecutesInTheCaller() {
        var result = analyze("Inline");
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        assertEquals(1, result.graph().threadCount());
        assertTrue(result.graph().events().stream().noneMatch(e -> e.kind() == CREATE));
        assertTrue(result.graph().events().stream().anyMatch(e -> e.kind() == REQUIRE && e.tid() == 0));
    }

    @Test
    void soleThreadWithoutANotifierBlocks() {
        var result = analyze("Waiting");
        assertEquals(GLOBAL_BLOCKED, result.status(), result.reason());
        assertEquals(1, result.witness().blocked().size());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Timed", "BadName", "DirectAfterJoin"})
    void unsupportedCommunicationCannotJustifySafety(String name) {
        var result = analyze(name);
        assertEquals(UNKNOWN, result.status());
        assertFalse(result.reason().isBlank());
        assertNull(result.witness());
    }
}
