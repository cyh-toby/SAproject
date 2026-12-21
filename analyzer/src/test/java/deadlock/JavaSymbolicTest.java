package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Program;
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
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Symbolic inputs must describe one execution shared by all the Java threads. */
class JavaSymbolicTest {
    @TempDir
    static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var source = Files.writeString(classes.resolve("Cases.java"), """
                package symbolic;
                class Rare {
                    public static void main(int x, boolean enabled) throws Exception {
                        x = x * 17 + 19;
                        int captured = x;
                        Object lock = new Object();
                        Thread worker = new Thread(() -> {
                            if (enabled && captured == 20987658) synchronized (lock) {}
                        });
                        synchronized (lock) {
                            worker.start();
                            worker.join();
                        }
                    }
                }
                class Orders {
                    static void acquire(Object a, Object b) {
                        synchronized (a) { synchronized (b) {} }
                    }
                    public static void main(int x, int y) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> { if (x + y == 42) acquire(a, b); }).start();
                        new Thread(() -> { if (x == 73) acquire(b, a); }).start();
                    }
                }
                class Exclusive {
                    public static void main(int x) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> { if (x == 9137) Orders.acquire(a, b); }).start();
                        new Thread(() -> { if (x != 9137) Orders.acquire(b, a); }).start();
                    }
                }
                class Fields extends Thread {
                    final int key;
                    final Object gate;
                    Fields(int x, Object gate) { key = x; this.gate = gate; }
                    int decode() { return key ^ 255; }
                    @Override public void run() {
                        if (decode() == 0x1234) synchronized (gate) {}
                    }
                    public static void main(int x) throws Exception {
                        Object gate = new Object();
                        Fields worker = new Fields(x, gate);
                        synchronized (gate) {
                            worker.start();
                            worker.join();
                        }
                    }
                }
                class Overflow {
                    static int increment(int x) { return x + 1; }
                    public static void main(int x) throws Exception {
                        if (increment(x) == Integer.MIN_VALUE) Thread.currentThread().join();
                    }
                }
                class Loop {
                    public static void main(int n) throws Exception {
                        int i = 0;
                        while (i < n) i++;
                        if (i == 4) Thread.currentThread().join();
                    }
                }
                class Indexed {
                    public static void main(int x) throws Exception {
                        Object[] locks = { new Object(), new Object() };
                        Thread child = new Thread(() -> { synchronized (locks[x & 1]) {} });
                        synchronized (locks[1]) {
                            child.start();
                            child.join();
                        }
                    }
                }
                class Disjoint {
                    public static void main(int x) throws Exception {
                        Object[] locks = { new Object(), new Object() };
                        Thread child = new Thread(() -> { synchronized (locks[x & 1]) {} });
                        synchronized (locks[(x + 1) & 1]) {
                            child.start();
                            child.join();
                        }
                    }
                }
                class Gap {
                    static void unsupported() throws Exception {
                        Object gate = new Object();
                        synchronized (gate) { gate.wait(1L); }
                    }
                    public static void main(int x) throws Exception {
                        if (x == 503) unsupported();
                    }
                }
                class SingleWait {
                    public static void main(int x) throws Exception {
                        if (x == 503) {
                            Object gate = new Object();
                            synchronized (gate) { gate.wait(); }
                        }
                    }
                }
                class InfeasibleGap {
                    public static void main(int x) throws Exception {
                        if (x > 0 && x <= 0) Gap.unsupported();
                    }
                }
                class RingOrGap {
                    public static void main(int x) throws Exception {
                        if (x == 1999) Thread.currentThread().join();
                        else Gap.unsupported();
                    }
                }
                class Parsed {
                    public static void main(String[] args) throws Exception {
                        int x = Integer.parseInt(args[0]);
                        if (x == -90123) Thread.currentThread().join();
                    }
                }
                class LabRange {
                    static void LabRange(int x) throws Exception {
                        if (x > 10000 || x < -10000) Thread.currentThread().join();
                    }
                }
                class main {
                    public static void main(int x) throws Exception {
                        if (x == 50000) Thread.currentThread().join();
                    }
                }
                interface Worker { void run(int x) throws Exception; }
                class Impl implements Worker {
                    public void run(int x) throws Exception {
                        if (x == 37) Thread.currentThread().join();
                    }
                }
                class ViaInterface {
                    public static void main(int x) throws Exception {
                        Worker w = new Impl();
                        w.run(x);
                    }
                }
                class LongGap {
                    static long t;
                    public static void main(int x) throws Exception {
                        if (x == 37) Thread.currentThread().join();
                        else if (t > 0L) t = 1L;
                    }
                }
                class Optional {
                    public static void main(String[] args) throws Exception {
                        if (args.length == 0) Thread.currentThread().join();
                        else Integer.parseInt(args[0]);
                    }
                }
                class Forwarded {
                    static int read(String[] values) { return Integer.parseInt(values[0]); }
                    public static void main(String[] args) throws Exception {
                        if (args.length == 1 && read(args) == 37) Thread.currentThread().join();
                    }
                }
                class LabEdge {
                    static int LabEdge(int x) throws Exception {
                        if (x == -10000) Thread.currentThread().join();
                        return x;
                    }
                }
                class Division {
                    public static void main(int x) throws Exception {
                        if (10 / x == 5) Thread.currentThread().join();
                    }
                }
                class Select {
                    public static void main(int x) throws Exception {
                        switch (x) {
                            case -7: return;
                            case 8192: Thread.currentThread().join(); break;
                            default: break;
                        }
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "--release", "17", "-g", "-classpath", classes.toString(),
                "-d", classes.toString(), source.toString()));
    }

    private static Program entry(String name, String types) {
        return TaiEFrontend.load(classes, "<symbolic." + name + ": void main(" + types + ")>");
    }

    private static Analyzer.Result analyze(Program program, Map<Integer, Integer> fixed) {
        return Analyzer.analyze(program, Bounds.DEFAULT, fixed, 5_000);
    }

    private static Analyzer.Result symbolic(String name) {
        return analyze(entry(name, "int"), Map.of());
    }

    private static Candidate ring(Analyzer.Result result, int size) {
        assertEquals(DEADLOCK, result.status(), result.reason());
        assertNotNull(result.witness());
        assertEquals(size, result.witness().cycle().size());
        assertEquals(size, result.waits().size());
        return result.witness();
    }

    private static void noRing(Analyzer.Result result) {
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        assertNull(result.witness());
    }

    @Test
    void originalInputsSurviveReassignmentAndLambdaCapture() {
        var program = entry("Rare", "int,boolean");
        var witness = ring(analyze(program, Map.of()), 2);
        // Multiplication by 17 is invertible modulo 2^32.
        assertEquals(List.of(1_234_567, 1), witness.inputs());
        assertEquals(1, witness.cycle().stream().filter(s -> s.kind() == JOIN).count());
        assertEquals(1, witness.cycle().stream().filter(s -> s.kind() == REQUIRE).count());
    }

    @Test
    void oneFixedParameterLeavesTheOtherSymbolic() {
        assertEquals(List.of(1_234_567, 1),
                ring(analyze(entry("Rare", "int,boolean"), Map.of(0, 1_234_567)), 2).inputs());
    }

    @Test
    void aFixedFalseFlagExcludesTheOnlyWait() {
        noRing(analyze(entry("Rare", "int,boolean"), Map.of(1, 0)));
    }

    @Test
    void fixingEveryParameterAllowsConcreteConfirmation() {
        var program = entry("Rare", "int,boolean");
        assertEquals(List.of(1_234_567, 1), ring(analyze(program, Map.of(0, 1_234_567, 1, 1)), 2).inputs());
        noRing(analyze(program, Map.of(0, 1_234_566, 1, 1)));
    }

    @Test
    void bothWorkersConstrainTheSamePairOfInputs() {
        var witness = ring(analyze(entry("Orders", "int,int"), Map.of()), 2);
        assertEquals(List.of(73, -31), witness.inputs());
        assertTrue(witness.cycle().stream().allMatch(s -> s.kind() == REQUIRE));
    }

    @Test
    void fixingTheWrongSumEliminatesAllCycles() {
        noRing(analyze(entry("Orders", "int,int"), Map.of(1, -30)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Exclusive", "Disjoint", "InfeasibleGap"})
    void incompatibleConstraintsCannotCreateWaitsOrCoverageGaps(String name) {
        noRing(symbolic(name));
    }

    @Test
    void symbolicValuesCrossConstructorsPublishedFieldsAndReturnValues() {
        assertEquals(List.of(0x1234 ^ 255), ring(symbolic("Fields"), 2).inputs());
    }

    @Test
    void incrementUsesJavaIntOverflow() {
        assertEquals(List.of(Integer.MAX_VALUE), ring(symbolic("Overflow"), 1).inputs());
    }

    @Test
    void theFourthIterationCanReachTheWait() {
        var witness = ring(symbolic("Loop"), 1);
        assertEquals(List.of(4), witness.inputs());
        assertEquals(4, witness.prefix().stream().filter(s -> s.kind() == ITER).count());
    }

    @Test
    void reducingTheBudgetExcludesThatWaitForEveryInput() {
        noRing(Analyzer.analyze(entry("Loop", "int"), new Bounds(4, 3, 3, 16), Map.of(), 5_000));
    }

    @Test
    void symbolicArrayIndexMustAliasTheParentsMonitor() {
        var witness = ring(symbolic("Indexed"), 2);
        assertEquals(1, witness.inputs().get(0) & 1);
    }

    @Test
    void anEvenInputCannotAliasTheSecondArrayElement() {
        noRing(analyze(entry("Indexed", "int"), Map.of(0, -2)));
    }

    @Test
    void aReachableUntimedWaitCanBlockTheWholeProgram() {
        var result = symbolic("SingleWait");
        assertEquals(GLOBAL_BLOCKED, result.status(), result.reason());
        assertEquals(List.of(503), result.witness().inputs());
        assertEquals(1, result.witness().blocked().size());
        noRing(analyze(entry("SingleWait", "int"), Map.of(0, 0)));
    }

    @Test
    void aReachableUnsupportedBranchPreventsANegativeConclusion() {
        var result = symbolic("Gap");
        assertEquals(UNKNOWN, result.status());
        assertFalse(result.reason().isBlank());
        assertNull(result.witness());
        noRing(analyze(entry("Gap", "int"), Map.of(0, 0)));
    }

    @Test
    void aProvenCycleTakesPrecedenceOverAnUnrelatedUnsupportedInput() {
        assertEquals(List.of(1999), ring(symbolic("RingOrGap"), 1).inputs());
    }

    @Test
    void commandLineNumbersAppearInTheWitness() {
        var program = TaiEFrontend.load(classes, "<symbolic.Parsed: void main(java.lang.String[])>", 1);
        assertEquals(List.of(-90_123), ring(analyze(program, Map.of()), 1).inputs());
        noRing(analyze(program, Map.of(0, 90_123)));
    }

    @Test
    void infersTheSlotOfADirectParse() {
        assertEquals(List.of(-90_123), ring(analyze(entry("Parsed", "java.lang.String[]"), Map.of()), 1).inputs());
    }

    @Test
    void labEntriesUseTheInclusiveCourseDomain() {
        noRing(analyze(TaiEFrontend.load(classes, "symbolic.LabRange"), Map.of()));
        var program = TaiEFrontend.load(classes, "symbolic.LabEdge");
        assertEquals(List.of(-10_000), ring(analyze(program, Map.of()), 1).inputs());
    }

    @Test
    void aZeroDivisorDoesNotHideOtherInputs() {
        var program = entry("Division", "int");
        assertEquals(UNKNOWN, analyze(program, Map.of(0, 0)).status());
        assertEquals(List.of(2), ring(analyze(program, Map.of()), 1).inputs());
    }

    @Test
    void switchTargetsConstrainTheWitness() {
        assertEquals(List.of(8192), ring(symbolic("Select"), 1).inputs());
    }

    @Test
    void aClassNamedMainStillGetsTheFullIntegerDomain() {
        assertEquals(List.of(50_000), ring(symbolic("main"), 1).inputs());
    }

    @ParameterizedTest
    @ValueSource(strings = {"ViaInterface", "LongGap"})
    void indirectCallsAndAnUnrelatedUnsupportedComparisonCannotHideAWait(String name) {
        assertEquals(List.of(37), ring(symbolic(name), 1).inputs());
    }

    @Test
    void aFixedArgumentMustExistAndCannotSetTheSyntheticLength() {
        var program = entry("Optional", "java.lang.String[]");
        assertEquals(0, ring(analyze(program, Map.of()), 1).inputs().get(1));
        noRing(analyze(program, Map.of(0, 7)));
        var bad = analyze(program, Map.of(1, 0));
        assertEquals(UNKNOWN, bad.status());
        assertTrue(bad.reason().contains("--arg-count"), bad.reason());
    }

    @Test
    void aHelperReadingTheArrayCanConstrainAnInferredSlot() {
        var program = entry("Forwarded", "java.lang.String[]");
        assertEquals(List.of(37, 1), ring(analyze(program, Map.of()), 1).inputs());
        noRing(analyze(program, Map.of(0, 38)));
    }
}
