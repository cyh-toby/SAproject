package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Java programs where publication, class initialization or a later start changes reachability. */
@Isolated("Tai-e uses a global World")
class SharedBoundariesTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var source = Files.writeString(classes.resolve("Boundaries.java"), """
                package boundaries;

                class InitDepth {
                    static class C {
                        static int result;
                        static int value = g();
                        static int g() { result = 1; return result; }
                    }
                    static int f() { return C.value; }
                    public static void main(String[] args) throws Exception {
                        if (f() == 1) Thread.currentThread().join();
                    }
                }

                class Overwritten {
                    public static void main(int slot) throws Exception {
                        int[] privateData = new int[1];
                        Object[] box = { privateData, null };
                        box[slot] = null;
                        new Thread(() -> {
                            if (box[0] != null) synchronized (box) {}
                        }).start();
                        privateData[0] = 1;
                        if (privateData[0] == 1) Thread.currentThread().join();
                    }
                }
                class SameSymbolicSlot {
                    public static void main(int input) throws Exception {
                        int[] privateData = new int[1];
                        Object[] box = new Object[2];
                        int slot = input & 1;
                        box[slot] = privateData;
                        box[slot] = null;
                        new Thread(() -> {
                            if (box[0] != null) synchronized (box) {}
                        }).start();
                        privateData[0] = 1;
                        if (privateData[0] == 1 && input == 19) Thread.currentThread().join();
                    }
                }

                class LaterSibling {
                    static volatile boolean ready;
                    public static void main(String[] args) throws Exception {
                        Object gate = new Object();
                        Thread target = new Thread(() -> { synchronized (gate) {} });
                        Thread waiter = new Thread(() -> {
                            if (ready) {
                                try { target.join(); } catch (InterruptedException e) {}
                            }
                        });
                        synchronized (gate) {
                            waiter.start();
                            target.start();
                            ready = true;
                            waiter.join();
                        }
                    }
                }
                class JoinBeforeBirth {
                    static int returned;
                    public static void main(int mode) throws Exception {
                        Object gate = new Object();
                        Thread target = new Thread(() -> { synchronized (gate) {} });
                        Thread waiter = new Thread(() -> {
                            try { target.join(); } catch (InterruptedException e) {}
                            returned = 1;
                        });
                        synchronized (gate) {
                            waiter.start();
                            waiter.join();
                            target.start();
                            if (mode == 1 && returned == 1) Thread.currentThread().join();
                        }
                    }
                }
                class BranchStart {
                    static volatile boolean ready;
                    static int branch;
                    public static void main(int route, int choice) throws Exception {
                        Object gate = new Object();
                        Thread target = new Thread(() -> {
                            if (branch == choice) synchronized (gate) {}
                        });
                        Thread waiter = new Thread(() -> {
                            if (ready) {
                                try { target.join(); } catch (InterruptedException e) {}
                            }
                        });
                        synchronized (gate) {
                            waiter.start();
                            if (route == 17) {
                                branch = 1;
                                target.start();
                            } else {
                                branch = 2;
                                target.start();
                            }
                            ready = true;
                            waiter.join();
                        }
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-classpath", classes.toString(),
                "-d", classes.toString(), source.toString()));
    }

    private static Analyzer.Result analyze(String name, Bounds bounds, Map<Integer, Integer> fixed) {
        var entry = TaiEFrontend.load(classes, "boundaries." + name);
        return Analyzer.analyzeShared(entry, bounds, fixed, 10_000);
    }

    private static void noRing(Analyzer.Result result) {
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        assertNull(result.witness());
    }

    private static Candidate mainJoinsItself(Analyzer.Result result, Integer... inputs) {
        assertEquals(DEADLOCK, result.status(), result.reason());
        var w = result.witness();
        assertEquals(List.of(inputs), w.inputs());
        assertEquals(1, w.cycle().size());
        var join = w.cycle().get(0);
        assertEquals(JOIN, join.kind());
        assertEquals(0, join.tid());
        assertEquals(0, join.arg());
        return w;
    }

    private static Candidate siblingRing(Analyzer.Result result) {
        assertEquals(DEADLOCK, result.status(), result.reason());
        var w = result.witness();
        var starts = w.prefix().stream().filter(e -> e.kind() == CREATE).toList();
        assertEquals(2, starts.size());
        int waiter = starts.get(0).arg(), target = starts.get(1).arg();
        assertNotEquals(waiter, target);
        assertEquals(3, result.waits().size());
        assertTrue(result.waits().stream().anyMatch(e -> e.request().tid() == 0
                && e.request().kind() == JOIN && e.owner() == waiter));
        assertTrue(result.waits().stream().anyMatch(e -> e.request().tid() == waiter
                && e.request().kind() == JOIN && e.owner() == target));
        assertTrue(result.waits().stream().anyMatch(e -> e.request().tid() == target
                && e.request().kind() == REQUIRE && e.owner() == 0));
        return w;
    }

    @Test
    void classInitializerKeepsTheCallersDepthWithoutAddingAnOrdinaryCall() {
        noRing(analyze("InitDepth", new Bounds(1, 4, 3, 16), Map.of()));
        var w = mainJoinsItself(analyze("InitDepth", new Bounds(2, 4, 3, 16), Map.of()));
        var write = w.prefix().stream().filter(e -> e.kind() == WRITE
                && e.site().method().endsWith("int g()>")).findFirst().orElseThrow();
        assertEquals(2, write.site().calls().size());
        assertTrue(w.cycle().get(0).site().calls().isEmpty());
    }

    @Test
    void publicationFollowsOnlyTheReferencesStillInTheArray() {
        mainJoinsItself(analyze("Overwritten", Bounds.DEFAULT, Map.of(0, 0)), 0);
        var live = analyze("Overwritten", Bounds.DEFAULT, Map.of(0, 1));
        assertEquals(UNKNOWN, live.status(), live.reason());
        assertNull(live.witness());
        mainJoinsItself(analyze("SameSymbolicSlot", Bounds.DEFAULT, Map.of()), 19);
    }

    @Test
    void aReadCanProveThatTheLaterSiblingAlreadyStarted() {
        var w = siblingRing(analyze("LaterSibling", Bounds.DEFAULT, Map.of()));
        var read = w.prefix().stream().filter(e -> e.kind() == READ).findFirst().orElseThrow();
        assertEquals(1, read.arg());
        assertEquals(2, w.prefix().subList(0, w.prefix().indexOf(read)).stream()
                .filter(e -> e.kind() == CREATE).count());
    }

    @Test
    void joiningAnUnstartedSiblingReturnsBeforeItsFutureStart() {
        noRing(analyze("JoinBeforeBirth", Bounds.DEFAULT, Map.of(0, 0)));
        var w = mainJoinsItself(analyze("JoinBeforeBirth", Bounds.DEFAULT, Map.of()), 1);
        var starts = w.prefix().stream().filter(e -> e.kind() == CREATE).toList();
        assertEquals(2, starts.size());
        var returned = w.prefix().stream().filter(e -> e.kind() == WRITE
                && e.tid() == starts.get(0).arg()).findFirst().orElseThrow();
        assertTrue(w.prefix().indexOf(returned) < w.prefix().indexOf(starts.get(1)));
    }

    @Test
    void aJoinUsesOnlyTheChosenStartOfTheSameThreadObject() {
        var bounds = new Bounds(4, 4, 3, 3);
        var first = siblingRing(analyze("BranchStart", bounds, Map.of(1, 1)));
        assertEquals(List.of(17, 1), first.inputs());
        var second = siblingRing(analyze("BranchStart", bounds, Map.of(1, 2)));
        assertNotEquals(17, second.inputs().get(0).intValue());
        assertEquals(2, second.inputs().get(1).intValue());
        noRing(analyze("BranchStart", bounds, Map.of(1, 3)));
    }
}
