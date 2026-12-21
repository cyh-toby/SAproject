package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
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
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Check how cross-thread writes affect branches, lock identities and reachable exceptions. */
@Isolated("Tai-e uses a global World")
class MemoryDependencyTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var source = Files.writeString(classes.resolve("DependencyCases.java"), """
                package dependency;

                // Adapt the UCLA Transfer protocol with a same-order control.
                class Transfer {
                    int balance = 100;
                    synchronized void pay(Transfer recipient) {
                        balance -= 7;
                        recipient.deposit();
                    }
                    synchronized void deposit() { balance += 7; }
                    public static void main(int route) {
                        Transfer a = new Transfer(), b = new Transfer();
                        new Thread(() -> a.pay(b)).start();
                        new Thread(() -> {
                            if (route == 73) b.pay(a);
                            else a.pay(b);
                        }).start();
                    }
                }

                class Observed {
                    int balance = 1;
                    synchronized void book() { balance += 7; }
                    synchronized int read() { return balance; }
                    synchronized int divide() { return 42 / balance; }
                    synchronized void copyTo(Observed other) { other.balance = balance + 1; }
                    synchronized void check() {
                            if (balance + 1 == 9) synchronized (Observed.class) {}
                    }
                    public static void main(int mode) throws InterruptedException {
                        Observed a = new Observed(), b = new Observed();
                        Thread writer = new Thread(() -> a.book());
                        Thread reader = new Thread(() -> {
                            if (mode == 0 || mode == 1) a.check();
                            if (mode == 2) a.divide();
                            if (mode == 3 && a.read() == 8) synchronized (Observed.class) {}
                            if (mode == 4) a.copyTo(b);
                            if (mode == 5) b.check();
                        });
                        if (mode == 0) { reader.start(); writer.start(); }
                        else { writer.start(); reader.start(); }
                        reader.join();
                        writer.join();
                    }
                }

                class RHS {
                    int log;
                    static int take(Object gate) { synchronized (gate) { return 1; } }
                    public static void main(int n) throws InterruptedException {
                        RHS obj = new RHS();
                        Object gate = new Object();
                        Thread writer = new Thread(() -> obj.log = take(gate) / n);
                        synchronized (gate) { writer.start(); writer.join(); }
                    }
                }

                class Bookkeeping {
                    static int total;
                    static final int[] counters = new int[1];
                    static int compute(int n) { return n * 3 + 1; }
                    static void record(int[] alias) {
                        synchronized (alias) {
                            total++;
                            alias[0] += compute(total);
                        }
                    }
                    public static void main(int x) throws InterruptedException {
                        Object gate = new Object();
                        int[] local = counters;
                        Thread t = new Thread(() -> {
                            record(local);
                            if (x == 19) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            t.start();
                            record(counters);
                            t.join();
                        }
                    }
                }

                class OwnReads {
                    static int tmp;
                    int value;
                    public static void main(int x) throws InterruptedException {
                        Object gate = new Object();
                        OwnReads cell = new OwnReads();
                        int[] array = new int[1];
                        Thread t = new Thread(() -> {
                            tmp = x;
                            cell.value = tmp + 1;
                            array[0] = cell.value + 1;
                            if (array[0] == 25) synchronized (gate) {}
                        });
                        synchronized (gate) { t.start(); t.join(); }
                    }
                }

                class IncidentalRead {
                    static volatile int sample;
                    static int log;
                    static int observe(int n) { return n * n; }
                    static int guarded(Object gate) { synchronized (gate) { return 17; } }
                    public static void main(int x) throws InterruptedException {
                        Object gate = new Object();
                        Thread t = new Thread(() -> {
                            int local = observe(sample);
                            log = local;
                            local = x;
                            if (local == 37) log = guarded(gate);
                        });
                        synchronized (gate) { t.start(); sample = 8; t.join(); }
                    }
                }

                class Siblings {
                    static volatile int value;
                    static int read() { return value + 1; }
                    public static void main(int order) throws InterruptedException {
                        Object gate = new Object();
                        Thread reader = new Thread(() -> {
                            if (read() == 8) synchronized (gate) {}
                        });
                        Thread writer = new Thread(() -> value = 7);
                        synchronized (gate) {
                            if (order == 0) { reader.start(); writer.start(); }
                            else { writer.start(); reader.start(); }
                            reader.join();
                        }
                    }
                }

                class AfterJoin {
                    static int result;
                    public static void main(int x) throws InterruptedException {
                        Thread worker = new Thread(() -> result = 5);
                        worker.start();
                        worker.join();
                        if (x != 0) result = x;
                        if (result == 5) Thread.currentThread().join();
                    }
                }

                class BlockedWriter {
                    static int data;
                    public static void main(int x) {
                        Object a = new Object(), b = new Object();
                        data = x;
                        new Thread(() -> {
                            synchronized (b) {
                                if (data == 73) synchronized (a) {}
                            }
                        }).start();
                        synchronized (a) {
                            synchronized (b) { data = 0; }
                        }
                    }
                }

                class BeforeJoin {
                    static int value;
                    public static void main(int x) throws InterruptedException {
                        Object gate = new Object();
                        value = x;
                        Thread worker = new Thread(() -> {
                            if (value == 7) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            worker.start();
                            worker.join();
                            value = 7;
                        }
                    }
                }

                class Captured {
                    static volatile int value;
                    static int add(int n) { return n + 1; }
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        new Thread(() -> value = 7).start();
                        int snapshot = add(value);
                        Thread reader = new Thread(() -> {
                            if (snapshot == 8) synchronized (gate) {}
                        });
                        synchronized (gate) { reader.start(); reader.join(); }
                    }
                }

                class InstanceChoice {
                    volatile int value;
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        InstanceChoice cell = new InstanceChoice(), alias = cell;
                        Thread reader = new Thread(() -> {
                            if (cell.value == 1) synchronized (gate) {}
                        });
                        synchronized (gate) { reader.start(); alias.value = 1; reader.join(); }
                    }
                }

                class ArrayChoice {
                    static final int[] slots = new int[1];
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        int[] alias = slots;
                        Thread reader = new Thread(() -> {
                            int value;
                            synchronized (alias) { value = alias[0]; }
                            if (value == 1) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            reader.start();
                            synchronized (slots) { slots[0] = 1; }
                            reader.join();
                        }
                    }
                }

                class LockChoice {
                    static volatile Object lock = new Object();
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        Thread reader = new Thread(() -> { synchronized (lock) {} });
                        synchronized (gate) { reader.start(); lock = gate; reader.join(); }
                    }
                }

                class Divisor {
                    static volatile int divisor = 1;
                    static int ignored;
                    public static void main(String[] args) throws InterruptedException {
                        Thread t = new Thread(() -> ignored = 10 / divisor);
                        t.start();
                        divisor = 0;
                        t.join();
                    }
                }

                class BeforeUse {
                    static volatile int flag;
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        Thread reader = new Thread(() -> {
                            int sample = flag;
                            synchronized (gate) {
                                if (sample != 0) System.out.println(7);
                            }
                        });
                        synchronized (gate) { reader.start(); flag = 1; reader.join(); }
                    }
                }

                class DynamicAlias {
                    static final int[] a = {1, 0};
                    public static void main(int i) throws InterruptedException {
                        Object gate = new Object();
                        Thread reader = new Thread(() -> {
                            int v;
                            synchronized (a) { v = a[0]; }
                            if (v == 1) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            synchronized (a) { reader.start(); a[i & 1] = 0; }
                            reader.join();
                        }
                    }
                }

                class TwoLoads {
                    static volatile int flag;
                    public static void main(String[] args) throws InterruptedException {
                        new Thread(() -> flag = 1).start();
                        if (flag - flag != 0) Thread.currentThread().join();
                    }
                }

                class Chain {
                    static volatile int flag;
                    static byte copy(int a) { return (byte) -(a + 10); }
                    public static void main(String[] args) throws InterruptedException {
                        new Thread(() -> flag = 7).start();
                        int[] dst = {copy(flag)};
                        switch (dst[0]) {
                            case -17: case 6: case 11: Thread.currentThread().join();
                        }
                    }
                }

                class Publication {
                    static int flag;
                    public static void main(int x) throws InterruptedException {
                        Object gate = new Object();
                        new Thread(() -> {}).start();
                        flag = x;
                        Thread reader = new Thread(() -> {
                            if (flag == 57) synchronized (gate) {}
                        });
                        synchronized (gate) { reader.start(); reader.join(); }
                    }
                }

                class ReferenceCopy {
                    static volatile Object ref;
                    public static void main(int x) throws InterruptedException {
                        Object gate = new Object();
                        Thread t = new Thread(() -> {
                            Object[] a = {ref};
                            if (x == 4) synchronized (a[0]) {}
                        });
                        synchronized (gate) { t.start(); ref = gate; t.join(); }
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-classpath", classes.toString(),
                "-d", classes.toString(), source.toString()));
    }

    private static Analyzer.Result analyze(String name, Map<Integer, Integer> fixed, Analyzer.Status expected) {
        var result = Analyzer.analyze(TaiEFrontend.load(classes, "dependency." + name), Bounds.DEFAULT, fixed, 10_000);
        assertEquals(expected, result.status(), result.reason());
        assertNotNull(result.memory());
        assertNotNull(result.graph(), result.reason());
        if (expected == DEADLOCK) assertNotNull(result.witness());
        else assertNull(result.witness());
        if (expected == UNKNOWN) assertFalse(result.reason().isBlank());
        return result;
    }

    @Test
    void synchronizedUpdatesCanPrecedeAnOppositeLockOrder() {
        var r = analyze("Transfer", Map.of(), DEADLOCK);
        assertEquals(List.of(73), r.witness().inputs());
        assertEquals(2, r.waits().size());
        assertTrue(r.waits().stream().allMatch(w -> w.request().kind() == REQUIRE));
        // Slots may be allocated before slicing. The balance must not enter
        // the final scheduling query or the replay certificate.
        assertTrue(r.graph().events().stream().noneMatch(e -> e.kind() == READ || e.kind() == WRITE));
        assertTrue(r.memory().accesses().isEmpty());
        analyze("Transfer", Map.of(0, 0), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 4, 5})
    void sharedInstanceUpdatesCannotInventWaitsOrZeroDivisors(int mode) {
        var r = Analyzer.analyze(TaiEFrontend.load(classes, "dependency.Observed"),
                Bounds.DEFAULT, Map.of(0, mode), 10000);
        // Both possible balances (1 before book(), 8 afterwards) are
        // nonzero. No thread holds Observed.class while waiting for a.
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, r.status(), r.reason());
        assertNull(r.witness());
    }

    @ParameterizedTest
    @ValueSource(strings = {"InstanceChoice", "LockChoice"})
    void workerReadsTheParentsWriteBeforeAcquiringTheMonitor(String name) {
        var r = Analyzer.analyze(TaiEFrontend.load(classes, "dependency." + name),
                Bounds.DEFAULT, Map.of(), 10000);
        assertEquals(DEADLOCK, r.status(), r.reason());
        assertEquals(2, r.waits().size());
        assertTrue(r.waits().stream().anyMatch(w -> w.request().kind() == JOIN && w.owner() == 1));
        assertTrue(r.waits().stream().anyMatch(w -> w.request().kind() == REQUIRE && w.owner() == 0));
        var read = r.witness().prefix().stream().filter(s -> s.kind() == READ && s.tid() == 1)
                .findFirst().orElseThrow();
        int source = r.memory().accesses().get(read.eventId()).source();
        assertTrue(r.witness().prefix().stream().anyMatch(s -> s.eventId() == source
                && s.kind() == WRITE && s.tid() == 0 && s.arg() == read.arg()));
    }

    @Test
    void sharedReferenceCopiedThroughAPrivateArrayCanSelectALock() {
        checkGate("ReferenceCopy", 4);
        analyze("ReferenceCopy", Map.of(0, 0), NO_DEADLOCK_WITHIN_BOUNDS);
        analyze("ReferenceCopy", Map.of(0, 4), DEADLOCK);
    }

    @Test
    void omittingAnInstanceStoreStillEvaluatesItsRightHandSide() {
        var r = Analyzer.analyze(TaiEFrontend.load(classes, "dependency.RHS"),
                Bounds.DEFAULT, Map.of(0, 0), 10000);
        assertEquals(DEADLOCK, r.status(), r.reason());
        assertTrue(r.waits().stream().anyMatch(w -> w.request().kind() == JOIN));
    }

    @Test
    void unusedStaticAndArrayUpdatesDoNotPreventExitingOrBlocking() {
        checkGate("Bookkeeping", 19);
    }

    @Test
    void oneWorkerCanUseItsOwnWritesToChooseALock() {
        checkGate("OwnReads", 23);
    }

    @Test
    void aDiscardedValueDoesNotDiscardTheLockInTheRightHandSide() {
        checkGate("IncidentalRead", 37);
    }

    @Test
    void aDeadlockCanPreventTheConflictingWriteItself() {
        var r = analyze("BlockedWriter", Map.of(), DEADLOCK);
        assertEquals(List.of(73), r.witness().inputs());
        assertEquals(2, r.waits().size());
        assertTrue(r.waits().stream().allMatch(w -> w.request().kind() == REQUIRE));
        analyze("BlockedWriter", Map.of(0, 0), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void aParentWriteAfterJoinCannotInfluenceTheChild() {
        checkGate("BeforeJoin", 7);
    }

    @Test
    void evenAfterOtherStartsPublicationProvidesTheInitialValue() {
        checkGate("Publication", 57);
    }

    @Test
    void anInterveningLockRequestRemainsReachableBeforeTheFirstDependentBranch() {
        var r = analyze("BeforeUse", Map.of(), DEADLOCK);
        assertEquals(2, r.waits().size());
        assertTrue(r.witness().cycle().stream().anyMatch(s -> s.tid() == 1 && s.kind() == REQUIRE));
        assertTrue(r.witness().cycle().stream().anyMatch(s -> s.tid() == 0 && s.kind() == JOIN));
    }

    @Test
    void otherwiseIdenticalPathsArePartitionedByCrossThreadArrayAliases() {
        analyze("DynamicAlias", Map.of(0, 0), NO_DEADLOCK_WITHIN_BOUNDS);
        analyze("DynamicAlias", Map.of(0, 1), DEADLOCK);
        var any = analyze("DynamicAlias", Map.of(), DEADLOCK);
        assertEquals(1, any.witness().inputs().get(0) & 1);
    }

    private static void checkGate(String name, int trigger) {
        var result = analyze(name, Map.of(), DEADLOCK);
        assertEquals(List.of(trigger), result.witness().inputs());
        assertEquals(2, result.waits().size());
        assertTrue(result.waits().stream().anyMatch(w -> w.request().kind() == JOIN && w.owner() != 0));
        assertTrue(result.waits().stream().anyMatch(w -> w.request().kind() == REQUIRE && w.owner() == 0));
        analyze(name, Map.of(0, trigger + 1), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void siblingDependenciesAreIndependentOfExpansionOrder(int order) {
        var r = analyze("Siblings", Map.of(0, order), DEADLOCK);
        assertEquals(2, r.waits().size());
        var read = r.witness().prefix().stream().filter(s -> s.kind() == READ).findFirst().orElseThrow();
        assertEquals(7, read.arg());
        assertEquals(order == 0 ? 1 : 2, read.tid());
    }

    @Test
    void aLocalOverwriteAfterJoinKillsTheIncomingDependency() {
        var inherited = analyze("AfterJoin", Map.of(0, 0), DEADLOCK);
        assertEquals(1, inherited.waits().size());
        assertEquals(JOIN, inherited.waits().get(0).request().kind());
        analyze("AfterJoin", Map.of(0, 6), NO_DEADLOCK_WITHIN_BOUNDS);
        var result = analyze("AfterJoin", Map.of(0, 5), DEADLOCK);
        assertEquals(1, result.waits().size());
        assertEquals(JOIN, result.waits().get(0).request().kind());
        assertEquals(0, result.waits().get(0).owner());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Captured", "ArrayChoice"})
    void aCrossThreadPublicationCanEnableTheWait(String name) {
        var result = analyze(name, Map.of(), DEADLOCK);
        assertEquals(2, result.waits().size());
        assertTrue(result.waits().stream().anyMatch(w -> w.request().kind() == JOIN && w.owner() != 0));
        assertTrue(result.waits().stream().anyMatch(w -> w.request().kind() == REQUIRE && w.owner() == 0));
    }

    @Test
    void twoVolatileLoadsCanStraddleTheWrite() {
        var result = analyze("TwoLoads", Map.of(), DEADLOCK);
        assertEquals(List.of(0, 1), result.witness().prefix().stream()
                .filter(s -> s.kind() == READ).map(s -> s.arg()).toList());
        assertEquals(1, result.waits().size());
        assertEquals(JOIN, result.waits().get(0).request().kind());
    }

    @Test
    void aPublishedValueCanReachASwitchThroughAnArray() {
        var result = analyze("Chain", Map.of(), DEADLOCK);
        assertTrue(result.witness().prefix().stream().anyMatch(s -> s.kind() == READ && s.arg() == 7));
        assertEquals(1, result.waits().size());
        assertEquals(JOIN, result.waits().get(0).request().kind());
    }

    @Test
    void aReachableZeroDivisorPreventsASafetyConclusion() {
        var result = analyze("Divisor", Map.of(), UNKNOWN);
        assertTrue(result.reason().contains("division by zero"), result.reason());
    }
}
