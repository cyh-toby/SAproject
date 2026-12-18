package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Program;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** End-to-end SC tests on ordinary Java bytecode. Never start the target threads in this JVM. */
@Isolated("Tai-e uses a global World")
class SharedGlobalsTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var source = Files.writeString(classes.resolve("Globals.java"), """
                package globals;

                class Visible {
                    static volatile int flag;
                    public static void main(int x) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> {
                            synchronized (a) {
                                flag = x;
                                synchronized (b) {}
                            }
                        }).start();
                        new Thread(() -> {
                            synchronized (b) {
                                if (flag == 42) synchronized (a) {}
                            }
                        }).start();
                    }
                }
                class BehindLock {
                    static volatile int flag;
                    public static void main(int x) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> {
                            synchronized (a) {
                                synchronized (b) { flag = x; }
                            }
                        }).start();
                        new Thread(() -> {
                            synchronized (b) {
                                if (flag == 42) synchronized (a) {}
                            }
                        }).start();
                    }
                }
                class BehindJoin {
                    static volatile boolean ready;
                    public static void main(String[] args) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            if (ready) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            worker.join();
                            ready = true;
                        }
                    }
                }
                class GuardedWrite {
                    static boolean ready;
                    public static void main(int x) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            if (ready && x != 17) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            if (x == 17) ready = true;
                            worker.join();
                        }
                    }
                }
                class CircularData {
                    static volatile boolean request, ack;
                    public static void main(String[] args) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            if (request) {
                                ack = true;
                                synchronized (gate) {}
                            }
                        });
                        synchronized (gate) {
                            worker.start();
                            if (ack) request = true;
                            worker.join();
                        }
                    }
                }

                class Snapshot {
                    static volatile int level = -7;
                    public static void main(int wanted) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            if (level == wanted) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            level = 29;
                            worker.join();
                        }
                    }
                }
                class TwoReads {
                    static volatile int flag;
                    static int sample() { return flag; }
                    public static void main(int reverse) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            for (int i = 0; i < 2; i++) {
                                if (sample() != (i ^ reverse)) return;
                            }
                            synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            flag = 1;
                            worker.join();
                        }
                    }
                }
                class BeforeStart {
                    static int value = 9;
                    public static void main(String[] args) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            if (value != 23) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            value = 11;
                            value = 23;
                            worker.start();
                            worker.join();
                        }
                    }
                }
                class AfterJoin {
                    static int value = 9;
                    public static void main(String[] args) throws Exception {
                        Thread worker = new Thread(() -> {
                            value = 11;
                            value = 23;
                        });
                        worker.start();
                        worker.join();
                        if (value != 23) Thread.currentThread().join();
                    }
                }
                class JoinedArithmetic {
                    static int left, sum;
                    static void publish(int x, int y) {
                        left = x;
                        sum = left + y;
                    }
                    public static void main(int x, int y) throws Exception {
                        Thread worker = new Thread(() -> publish(x, y));
                        worker.start();
                        worker.join();
                        if (left == 73 && sum == 42) Thread.currentThread().join();
                    }
                }
                class OutsideWriter {
                    static volatile boolean enabled;
                    public static void main(boolean input) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            if (enabled) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            new Thread(() -> enabled = input).start();
                            worker.join();
                        }
                    }
                }
                class Consistency {
                    static int a, b;
                    public static void main(int split) throws Exception {
                        Object state = new Object(), gate = new Object();
                        Thread worker = new Thread(() -> {
                            synchronized (state) {
                                if (a == 1 && b == 0) synchronized (gate) {}
                            }
                        });
                        synchronized (gate) {
                            worker.start();
                            if (split == 1) {
                                synchronized (state) { a = 1; }
                                synchronized (state) { b = 1; }
                            } else {
                                synchronized (state) { a = 1; b = 1; }
                            }
                            worker.join();
                        }
                    }
                }

                class Left { static int state; }
                class Right { static int state; }
                class DistinctOwners {
                    public static void main(String[] args) throws Exception {
                        Left.state = 0;
                        Right.state = 0;
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            if (Right.state == 7) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            Left.state = 7;
                            worker.join();
                        }
                    }
                }
                class GlobalInts {
                    static final int[] slots = new int[2];
                    public static void main(int x) throws Exception {
                        Object gate = new Object();
                        int[] alias = slots;
                        Thread worker = new Thread(() -> {
                            if (alias[1] == -57) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            slots[1] = x;
                            worker.join();
                        }
                    }
                }
                class GlobalBooleans {
                    static final boolean[] slots = new boolean[1];
                    public static void main(boolean enabled) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            if (slots[0]) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            slots[0] = enabled;
                            worker.join();
                        }
                    }
                }
                class DistinctArrays {
                    static final int[] left = new int[1], right = new int[1];
                    public static void main(String[] args) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            if (right[0] == 7) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            left[0] = 7;
                            worker.join();
                        }
                    }
                }
                class Discarded {
                    static int ignored;
                    static int read(Object gate) {
                        synchronized (gate) { return 1; }
                    }
                    public static void main(String[] args) throws Exception {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> ignored = read(gate));
                        synchronized (gate) {
                            worker.start();
                            worker.join();
                        }
                    }
                }
                class InstanceWrite {
                    int value;
                    public static void main(String[] args) throws Exception {
                        InstanceWrite shared = new InstanceWrite();
                        Thread worker = new Thread(() -> shared.value = 1);
                        worker.start();
                        worker.join();
                        if (shared.value == 1) Thread.currentThread().join();
                    }
                }
                class GuardedGap {
                    static volatile boolean signal;
                    public static void main(int x) throws Exception {
                        Thread producer = new Thread(() -> { if (x == 3) signal = true; });
                        producer.start();
                        producer.join();
                        if (signal) {
                            Object gate = new Object();
                            synchronized (gate) { gate.wait(1L); }
                        }
                        if (x == 17) Thread.currentThread().join();
                    }
                }
                class ConditionalStart {
                    static int route;
                    public static void main(int x) throws Exception {
                        Thread producer = new Thread(() -> route = x);
                        producer.start();
                        producer.join();
                        if (route == 91) {
                            Object gate = new Object();
                            Thread child = new Thread(() -> { synchronized (gate) {} });
                            synchronized (gate) {
                                child.start();
                                child.join();
                            }
                        }
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-classpath", classes.toString(),
                "-d", classes.toString(), source.toString()));
    }

    private static Program entry(String name) {
        return TaiEFrontend.load(classes, "globals." + name);
    }

    private static Analyzer.Result analyze(String name, Map<Integer, Integer> fixed) {
        return Analyzer.analyzeShared(entry(name), Bounds.DEFAULT, fixed, 10_000);
    }

    private static void noRing(Analyzer.Result result) {
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        assertNull(result.witness());
        assertTrue(result.waits().isEmpty());
    }

    private static Candidate ring(Analyzer.Result result, int size, Integer... inputs) {
        assertEquals(DEADLOCK, result.status(), result.reason());
        var witness = result.witness();
        assertNotNull(witness);
        // Read values and clocks are internal, never extra entry arguments.
        assertEquals(List.of(inputs), witness.inputs());
        assertEquals(size, witness.cycle().size());
        assertEquals(size, result.waits().size());
        for (int i = 0; i < size; i++) {
            var wait = result.waits().get(i);
            assertEquals(witness.cycle().get(i), wait.request());
            assertEquals(witness.cycle().get((i + 1) % size).tid(), wait.owner());
            if (wait.request().kind() == REQUIRE) {
                assertNotNull(wait.acquisition());
                assertEquals(wait.request().arg(), wait.acquisition().arg());
                assertTrue(witness.prefix().contains(wait.acquisition()));
            } else {
                assertEquals(JOIN, wait.request().kind());
                assertEquals(wait.owner(), wait.request().arg());
            }
        }
        return witness;
    }

    private static List<Candidate.Step> reads(Candidate w) {
        return w.prefix().stream().filter(s -> s.kind() == READ).toList();
    }

    private static Candidate.Step writeOf(Candidate w, int value) {
        return w.prefix().stream().filter(s -> s.kind() == WRITE && s.arg() == value)
                .findFirst().orElseThrow(() -> new AssertionError("Missing write of " + value + " in " + w));
    }

    @Test
    void jointSolutionNeedsTheWriterToReachTheStoreBeforeBlocking() {
        var witness = ring(analyze("Visible", Map.of()), 2, 42);
        assertTrue(witness.cycle().stream().allMatch(s -> s.kind() == REQUIRE));
        assertEquals(1, reads(witness).size());
        var read = reads(witness).get(0);
        var write = writeOf(witness, 42);
        assertEquals(42, read.arg());
        assertNotEquals(write.tid(), read.tid());
        assertTrue(witness.prefix().indexOf(write) < witness.prefix().indexOf(read));
        ring(analyze("Visible", Map.of(0, 42)), 2, 42);
        noRing(analyze("Visible", Map.of(0, 43)));
        noRing(analyze("BehindLock", Map.of(0, 42)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BehindLock", "BehindJoin", "GuardedWrite", "CircularData"})
    void aSourceMustBeEnabledCompletedAndStrictlyEarlier(String name) {
        noRing(analyze(name, Map.of()));
    }

    @Test
    void anUnorderedReadCanSeeEitherTheInitializerOrTheStore() {
        for (int wanted : List.of(-7, 29)) {
            var w = ring(analyze("Snapshot", Map.of(0, wanted)), 2, wanted);
            assertEquals(1, reads(w).size());
            var read = reads(w).get(0);
            assertEquals(wanted, read.arg());
            assertEquals(wanted == 29, w.prefix().indexOf(writeOf(w, 29)) < w.prefix().indexOf(read));
        }
        noRing(analyze("Snapshot", Map.of(0, 0)));
    }

    @Test
    void successiveReadsAtOneCallSiteMaySeeAnUpdateButCannotGoBackwards() {
        var w = ring(analyze("TwoReads", Map.of()), 2, 0);
        assertEquals(2, w.prefix().stream().filter(s -> s.kind() == ITER).count());
        var samples = reads(w);
        assertEquals(List.of(0, 1), samples.stream().map(Candidate.Step::arg).toList());
        var first = samples.get(0);
        var second = samples.get(1);
        assertEquals(first.tid(), second.tid());
        assertEquals(first.site().method(), second.site().method());
        assertEquals(first.site().index(), second.site().index());
        assertEquals(first.site().calls(), second.site().calls());
        assertNotEquals(first.site().iteration(), second.site().iteration());
        assertNotEquals(first.eventId(), second.eventId());
        int update = w.prefix().indexOf(writeOf(w, 1));
        assertTrue(w.prefix().indexOf(first) < update && update < w.prefix().indexOf(second));
        noRing(analyze("TwoReads", Map.of(0, 1)));
        noRing(Analyzer.analyzeShared(entry("TwoReads"), new Bounds(4, 1, 3, 16), Map.of(), 10_000));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BeforeStart", "AfterJoin", "DistinctOwners", "DistinctArrays"})
    void orderedWritesMustNotBeLostAndUnrelatedLocationsMustNotAlias(String name) {
        noRing(analyze(name, Map.of()));
    }

    @Test
    void partialAssignmentsConstrainAChainOfReadsAndWrites() {
        ring(analyze("JoinedArithmetic", Map.of()), 1, 73, -31);
        ring(analyze("JoinedArithmetic", Map.of(0, 73)), 1, 73, -31);
        noRing(analyze("JoinedArithmetic", Map.of(1, -30)));
    }

    @Test
    void slicingRetainsTheWriterOutsideTheWaitCycle() {
        var w = ring(analyze("OutsideWriter", Map.of()), 2, 1);
        assertEquals(2, w.prefix().stream().filter(s -> s.kind() == CREATE).count());
        var write = writeOf(w, 1);
        assertTrue(w.cycle().stream().noneMatch(s -> s.tid() == write.tid()));
        assertEquals(1, reads(w).size());
        var read = reads(w).get(0);
        assertEquals(1, read.arg());
        assertTrue(w.cycle().stream().anyMatch(s -> s.tid() == read.tid()));
        assertTrue(w.prefix().indexOf(write) < w.prefix().indexOf(read));
        noRing(analyze("OutsideWriter", Map.of(0, 0)));
    }

    @Test
    void theReaderCanOnlyObserveTheIntermediateValueBetweenCriticalSections() {
        ring(analyze("Consistency", Map.of()), 2, 1);
        noRing(analyze("Consistency", Map.of(0, 0)));
    }

    @ParameterizedTest
    @CsvSource({"GlobalInts,-57", "GlobalBooleans,1"})
    void accessesToOneGlobalArraySlotCommunicate(String name, int expected) {
        ring(analyze(name, Map.of()), 2, expected);
        noRing(analyze(name, Map.of(0, 0)));
    }

    @Test
    void anUnusedStoreDoesNotEraseSynchronizationInItsRightHandSide() {
        ring(analyze("Discarded", Map.of()), 2);
    }

    @Test
    void joiningTheWriterExposesItsInstanceStoreToTheParent() {
        var result = analyze("InstanceWrite", Map.of());
        var w = ring(result, 1);
        assertEquals(JOIN, w.cycle().get(0).kind());
        assertEquals(0, w.cycle().get(0).arg());
        var write = writeOf(w, 1);
        var join = w.prefix().stream().filter(s -> s.kind() == JOIN).findFirst().orElseThrow();
        var read = reads(w).get(0);
        assertEquals(join.arg(), write.tid());
        assertEquals(0, read.tid());
        assertEquals(1, read.arg());
        assertTrue(w.prefix().indexOf(write) < w.prefix().indexOf(join));
        assertTrue(w.prefix().indexOf(join) < w.prefix().indexOf(read));
        assertEquals(write.eventId(), result.shared().accesses().get(read.eventId()).source());
    }

    @Test
    void coverageChecksUseTheSameMemoryConstraintsAsTheCycleQuery() {
        ring(analyze("GuardedGap", Map.of()), 1, 17);
        assertEquals(UNKNOWN, analyze("GuardedGap", Map.of(0, 3)).status());
        noRing(analyze("GuardedGap", Map.of(0, 4)));
    }

    @Test
    void aSharedReadCanControlWhetherAWorkerIsBorn() {
        var w = ring(analyze("ConditionalStart", Map.of()), 2, 91);
        assertEquals(2, w.prefix().stream().filter(s -> s.kind() == CREATE).count());
        noRing(analyze("ConditionalStart", Map.of(0, 90)));
    }

    @Test
    void theSameLoadedEntryCanUseEitherAnalysisWithoutLeakingState() {
        var p = entry("Visible");
        assertEquals(UNKNOWN, Analyzer.analyze(p, Bounds.DEFAULT, Map.of(), 10_000).status());
        ring(Analyzer.analyzeShared(p, Bounds.DEFAULT, Map.of(), 10_000), 2, 42);
        assertEquals(UNKNOWN, Analyzer.analyze(p, Bounds.DEFAULT, Map.of(), 10_000).status());
    }
}
