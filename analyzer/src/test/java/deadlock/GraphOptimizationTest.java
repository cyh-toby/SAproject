package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.replay.SharedReplay;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated("Tai-e uses a global World")
class GraphOptimizationTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var diamonds = IntStream.range(0, 24).mapToObj(i ->
                "if ((v & " + (1 << i) + ") != 0) y |= " + (1 << i) + ";").collect(Collectors.joining("\n"));
        var src = Files.writeString(classes.resolve("Cases.java"), """
                package optim;
                class Diamonds {
                    static int value;
                    public static void main(int x) throws InterruptedException {
                        value = x;
                        int v = value, y = 0;
                        %s
                        if (y == 0x555555) Thread.currentThread().join();
                    }
                }
                class Slice {
                    static int spare, base, needed;
                    public static void main(int x) throws InterruptedException {
                        base = x;
                        %s
                        needed = base + 1;
                        if (needed == 1234) Thread.currentThread().join();
                    }
                }
                class Sources {
                    static int a;
                    public static void main(int x) throws InterruptedException {
                        a = 17;
                        a = x;
                        int before = a;
                        Thread t = new Thread(() -> {
                            new Thread(() -> a = 19).start();
                            a = 41;
                        });
                        t.start();
                        if (before == 19) Thread.currentThread().join();
                    }
                }
                class PublishLast {
                    static int flag;
                    public static void main(int x) throws InterruptedException {
                        Object gate = new Object();
                        Thread reader = new Thread(() -> { if (flag == 73) synchronized (gate) {} });
                        flag = 73;
                        flag = 21;
                        flag = x;
                        synchronized (gate) { reader.start(); reader.join(); }
                    }
                }
                class StartChain {
                    static volatile int flag;
                    public static void main(int replace, int target) {
                        flag = 17;
                        new Thread(() -> {
                            flag = 31;
                            if (replace > 0) flag = 55;
                            new Thread(() -> {
                                if (flag == target) {
                                    try { Thread.currentThread().join(); }
                                    catch (InterruptedException ignored) {}
                                }
                            }).start();
                        }).start();
                        flag = 42;
                    }
                }
                class PrivateBranch {
                    int value;
                    public static void main(int x) throws InterruptedException {
                        PrivateBranch box = new PrivateBranch();
                        if (x == 37) box.value = 3;
                        else box.value = 7;
                        int captured = box.value;
                        Object gate = new Object();
                        Thread reader = new Thread(() -> { if (captured == 3) synchronized (gate) {} });
                        synchronized (gate) { reader.start(); reader.join(); }
                    }
                }
                class UnusedDivision {
                    static int divisor, unused;
                    public static void main(int x) {
                        divisor = x;
                        unused = 19 / divisor;
                    }
                }
                class ArrayGap {
                    static final int[] array = new int[2];
                    public static void main(int i) throws InterruptedException {
                        array[i & 1] = 1;
                        if (array[0] == 1) {
                            Object gate = new Object();
                            synchronized (gate) { gate.wait(); }
                        }
                    }
                }
                class OppositeIndex {
                    static final int[] array = new int[2];
                    public static void main(int i) throws InterruptedException {
                        array[i & 1] = 1;
                        if ((i & 1) == 1 && array[0] == 1) {
                            Object g = new Object();
                            synchronized (g) { g.wait(); }
                        }
                    }
                }
                class Certificate {
                    static int flag;
                    static void set() { flag = 11; }
                    public static void main(boolean unused) throws InterruptedException {
                        set();
                        if (flag == 11) Thread.currentThread().join();
                    }
                }
                class Counter {
                    static int count;
                    static synchronized void increment() { count++; }
                    static void update(boolean locked) { if (locked) increment(); else count++; }
                    public static void main(boolean locked, int expected) throws InterruptedException {
                        Thread a = new Thread(() -> update(locked));
                        Thread b = new Thread(() -> update(locked));
                        a.start(); b.start(); a.join(); b.join();
                        if (count == expected) Thread.currentThread().join();
                    }
                }
                class BranchLock {
                    static int selector;
                    static Object choose(Object a, Object b) {
                        if (selector == 7) return a;
                        return b;
                    }
                    public static void main(int x) throws InterruptedException {
                        Object a = new Object(), b = new Object();
                        synchronized (a) {
                            selector = x;
                            Thread t = new Thread(() -> { synchronized (choose(a, b)) {} });
                            t.start(); t.join();
                        }
                    }
                }
                class MutableConfig {
                    static int size = 6;
                    public static void main(int x) throws InterruptedException {
                        // The reader is compiled before the writer. Its folded
                        // branch has to be discarded when the later store appears.
                        Object gate = new Object();
                        Thread t = new Thread(() -> { if (size == 8) synchronized (gate) {} });
                        synchronized (gate) {
                            t.start();
                            new Thread(() -> { if (size == 6) size = x; }).start();
                            t.join();
                        }
                    }
                }
                class Ring {
                    static int size = 6;
                    public static void main(String[] args) {
                        if (args.length != 0) size = Integer.parseInt(args[0]);
                        Object[] locks = new Object[size];
                        for (int i = 0; i < size; ++i) locks[i] = new Object();
                        for (int i = 0; i < size; ++i) {
                            Object left = locks[i], right = locks[(i + 1) %% size];
                            new Thread(() -> { synchronized (left) { synchronized (right) {} } }).start();
                        }
                    }
                }
                class ReadIndex {
                    static int choice;
                    public static void main(int x) throws InterruptedException {
                        Object[] locks = { new Object(), new Object() };
                        Thread writer = new Thread(() -> choice = x);
                        writer.start(); writer.join();
                        synchronized (locks[1]) {
                            Thread reader = new Thread(() -> {
                                synchronized (locks[choice & 1]) {}
                            });
                            reader.start(); reader.join();
                        }
                    }
                }
                class Loop {
                    static int flag;
                    public static void main(int x) throws InterruptedException {
                        Thread worker = new Thread(() -> {
                            while (flag < x) flag++;
                        });
                        worker.start(); worker.join();
                        if (flag == 3) Thread.currentThread().join();
                    }
                }
                """.formatted(diamonds, "spare++;\n".repeat(100)));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "--release", "17", "-g", "-d", classes.toString(), src.toString()));
    }

    private static Analyzer.Result query(String name, Analyzer.Status expected, Map<Integer, Integer> fixed) {
        return query(name, expected, fixed, Bounds.DEFAULT);
    }

    private static Analyzer.Result query(String name, Analyzer.Status expected, Map<Integer, Integer> fixed, Bounds b) {
        var result = Analyzer.analyze(TaiEFrontend.load(classes, "optim." + name), b, fixed, 10_000);
        assertEquals(expected, result.status(), result.reason());
        return result;
    }

    @Test
    void twentyFourIndependentChoicesConvergeWithoutEnumeratingTheirProduct() {
        var r = query("Diamonds", DEADLOCK, Map.of());
        assertEquals(0x555555, r.witness().inputs().get(0) & 0xffffff);
        assertTrue(r.memory().merges() >= 24);
        assertTrue(r.graph().events().size() < 10);
    }

    @Test
    void slicingRetainsTransitiveSourcesAndEntrySlots() {
        var r = query("Slice", DEADLOCK, Map.of());
        assertEquals(List.of(1233), r.witness().inputs());
        assertEquals(200, r.memory().removed());
        assertEquals(2, r.memory().candidates());
        assertEquals(List.of(WRITE, READ, WRITE, READ),
                r.witness().prefix().stream().map(Candidate.Step::kind).toList());
    }

    @Test
    void excludeOverwrittenWritesAndDescendantsBornAfterTheRead() {
        var r = query("Sources", DEADLOCK, Map.of());
        assertEquals(List.of(19), r.witness().inputs());
        assertEquals(1, r.memory().candidates());
        query("Sources", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(0, 17));
    }

    @Test
    void childCanOnlyReadTheFinalWriteBeforeStart() {
        var r = query("PublishLast", DEADLOCK, Map.of());
        assertEquals(List.of(73), r.witness().inputs());
        assertEquals(1, r.memory().candidates());
        var prefix = r.witness().prefix();
        var writes = prefix.stream().filter(e -> e.kind() == WRITE).toList();
        assertEquals(List.of(73, 21, 73), writes.stream().map(Candidate.Step::arg).toList());
        var read = prefix.stream().filter(e -> e.kind() == READ && e.tid() == 1).findFirst().orElseThrow();
        assertEquals(73, read.arg());
        assertEquals(writes.get(2).eventId(), r.memory().accesses().get(read.eventId()).source());
        query("PublishLast", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(0, 21));
    }

    @Test
    void startChainKeepsConditionalAndConcurrentStores() {
        // 17 is hidden by 31 on every execution. 55 is conditional, and
        // main's final write can occur on either side of the grandchild's read.
        query("StartChain", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(1, 17));
        var initial = query("StartChain", DEADLOCK, Map.of(1, 31));
        assertTrue(initial.witness().inputs().get(0) <= 0);
        var replaced = query("StartChain", DEADLOCK, Map.of(1, 55));
        assertTrue(replaced.witness().inputs().get(0) > 0);
        for (int replace : List.of(0, 1)) {
            var result = query("StartChain", DEADLOCK, Map.of(0, replace, 1, 42));
            assertEquals(2, result.memory().candidates());
            var read = result.witness().prefix().stream().filter(e -> e.kind() == READ).findFirst().orElseThrow();
            assertEquals(2, read.tid());
            assertEquals(42, read.arg());
        }
    }

    @Test
    void privateFieldBranchesMergeBeforeThreadCreation() {
        var r = query("PrivateBranch", DEADLOCK, Map.of());
        assertEquals(List.of(37), r.witness().inputs());
        assertTrue(r.memory().merges() > 0);
        assertEquals(1, r.graph().events().stream().filter(e -> e.kind() == CREATE).count());
        query("PrivateBranch", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(0, 38));
    }

    @Test
    void slicingRetainsTheExceptionGuardOnAnUnusedDivision() {
        var invalid = query("UnusedDivision", UNKNOWN, Map.of(0, 0));
        assertTrue(invalid.reason().contains("division by zero"), invalid.reason());
        query("UnusedDivision", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(0, 1));
    }

    @Test
    void arrayRefinementAlsoAppliesToGlobalBlockage() {
        var safe = query("ArrayGap", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(0, 1));
        // Fixed distinct indices can be ruled out before allocating a clock.
        assertEquals(0, safe.memory().candidates());
        var symbolic = query("ArrayGap", GLOBAL_BLOCKED, Map.of());
        assertTrue(symbolic.memory().refinedReads() > 0);
        assertEquals(0, symbolic.witness().inputs().get(0) & 1);
        var disjoint = query("OppositeIndex", NO_DEADLOCK_WITHIN_BOUNDS, Map.of());
        assertTrue(disjoint.memory().refinedReads() > 0);
        var blocked = query("ArrayGap", GLOBAL_BLOCKED, Map.of(0, 0));
        assertEquals(REACQUIRE, blocked.witness().blocked().get(0).kind());
        assertTrue(blocked.witness().wakeups().isEmpty());
    }

    @Test
    void replayRejectsFabricatedMemoryAndInvalidInputsEvenWithTheRightWaitCycle() {
        var p = TaiEFrontend.load(classes, "optim.Certificate");
        var w = Analyzer.analyze(p, Bounds.DEFAULT, Map.of(), 10_000).witness();
        assertNotNull(w);
        var graph = p.javaExpansion().builder().build(Bounds.DEFAULT, Map.of(), () -> {}).slice();
        assertEquals(List.of(WRITE, READ), w.prefix().stream().map(Candidate.Step::kind).toList());
        assertEquals(1, SharedReplay.check(graph, Bounds.DEFAULT, w).waits().size());
        assertThrows(IllegalArgumentException.class, () ->
                SharedReplay.check(graph, new Bounds(0, 4, 3, 16), w));
        assertThrows(IllegalArgumentException.class, () -> SharedReplay.check(graph, Bounds.DEFAULT,
                new Candidate(List.of(2), w.prefix(), w.cycle())));
        for (int i = 0; i < w.prefix().size(); i++) {
            var steps = new ArrayList<>(w.prefix());
            var s = steps.get(i);
            for (var forged : List.of(new Candidate.Step(s.tid(), s.kind(), s.site(), 12, s.eventId()),
                    new Candidate.Step(s.tid(), s.kind(), s.site(), s.arg(), s.eventId() + 1),
                    new Candidate.Step(8, s.kind(), s.site(), s.arg(), s.eventId()))) {
                steps.set(i, forged);
                assertThrows(IllegalArgumentException.class, () -> SharedReplay.check(graph, Bounds.DEFAULT,
                        new Candidate(w.inputs(), steps, w.cycle())));
            }
        }
    }

    @Test
    void incrementsCanLoseAnUpdateOnlyWithoutTheClassMonitor() {
        query("Counter", DEADLOCK, Map.of(0, 0, 1, 1));
        query("Counter", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(0, 1, 1, 1));
        query("Counter", DEADLOCK, Map.of(0, 1, 1, 2));
        query("Counter", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(1, 3));
    }

    @Test
    void aGuardedReturnKeepsDifferentMonitorIdentitiesSeparate() {
        assertEquals(List.of(7), query("BranchLock", DEADLOCK, Map.of()).witness().inputs());
        query("BranchLock", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(0, 8));
    }

    @Test
    void aLaterWorkerStoreInvalidatesAnAlreadyFoldedReader() {
        var r = query("MutableConfig", DEADLOCK, Map.of());
        assertEquals(List.of(8), r.witness().inputs());
        assertTrue(r.memory().readSlots() >= 2);
        query("MutableConfig", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(0, 6));
    }

    @Test
    void aStableInitializerKeepsLoopSizesAndLockIdentitiesConcrete() {
        var p = TaiEFrontend.load(classes, "optim.Ring", 0);
        var r = Analyzer.analyze(p, new Bounds(4, 12, 3, 16), Map.of(), 10_000);
        assertEquals(DEADLOCK, r.status(), r.reason());
        assertEquals(6, r.witness().cycle().size());
        assertEquals(0, r.memory().readSlots());
        assertEquals(7, r.graph().threadCount());
    }

    @ParameterizedTest
    @ValueSource(ints = {4, 7})
    void checkReferenceChoicesAgainstEntryRestrictionsBeforeCreatingThreads(int budget) {
        var p = TaiEFrontend.load(classes, "optim.Ring", 1);
        var r = Analyzer.analyze(p, new Bounds(4, budget, 3, 16), Map.of(), 15_000);
        assertEquals(DEADLOCK, r.status(), r.reason());
        int size = r.witness().inputs().get(0);
        assertTrue(size >= 2 && 2 * size <= budget);
        assertEquals(size, r.witness().cycle().size());
        // n allocations leave at most budget - n launches, each with one feasible right fork.
        int limit = 1 + IntStream.range(1, budget).map(n -> Math.min(n, budget - n)).sum();
        assertTrue(r.graph().threadCount() <= limit, "Potential threads: " + r.graph().threadCount());
    }

    @Test
    void leaveReferenceChoicesDependingOnWritesForTheFullMemoryFormula() {
        var r = query("ReadIndex", DEADLOCK, Map.of());
        assertEquals(1, r.witness().inputs().get(0) & 1);
        assertTrue(r.memory().readSlots() > 0);
        query("ReadIndex", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(0, 8));
    }

    @Test
    void sharedLoopConditionSeesFreshWritesAndRespectsTheGlobalBudget() {
        var r = query("Loop", DEADLOCK, Map.of(), new Bounds(4, 3, 3, 16));
        assertEquals(List.of(3), r.witness().inputs());
        assertEquals(3, r.witness().prefix().stream().filter(s -> s.kind() == ITER).count());
        query("Loop", NO_DEADLOCK_WITHIN_BOUNDS, Map.of(), new Bounds(4, 2, 3, 16));
    }
}
