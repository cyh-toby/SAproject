package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Program;
import deadlock.replay.SharedReplay;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Cross-thread reference identity, visibility of publication, and independent replay. */
@Isolated("Tai-e uses a global World")
class SharedHeapTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        var source = Files.writeString(classes.resolve("HeapCases.java"), """
                package heapcases;
                class Box { volatile Object slot; }

                class Monotone {
                    public static void main(int reverse) throws InterruptedException {
                        Box box = new Box();
                        Object first = new Object(), gate = new Object();
                        box.slot = first;
                        Thread reader = new Thread(() -> {
                            Object a = box.slot;
                            Object b = box.slot;
                            if (reverse == 0 && a == first && b == gate) synchronized (b) {}
                            if (reverse == 1 && a == gate && b == first) synchronized (a) {}
                        });
                        synchronized (gate) {
                            reader.start();
                            box.slot = gate;
                            reader.join();
                        }
                    }
                }

                class SymbolicIndex {
                    public static void main(int index) throws InterruptedException {
                        Object gate = new Object();
                        Object[] locks = { new Object(), new Object() };
                        Thread reader = new Thread(() -> {
                            Object selected;
                            synchronized (locks) { selected = locks[0]; }
                            synchronized (selected) {}
                        });
                        synchronized (gate) {
                            synchronized (locks) {
                                reader.start();
                                locks[index & 1] = gate;
                            }
                            reader.join();
                        }
                    }
                }

                interface Action { void take(); }
                class Idle implements Action { public void take() {} }
                class Fresh implements Action {
                    final int token;
                    final Object target;
                    Fresh(int token, Object target) {
                        this.token = token;
                        this.target = target;
                    }
                    public void take() {
                        if (token == 73) synchronized (target) {}
                    }
                }
                class LateFactory {
                    volatile Action action, forwarded;
                    public static void main(int x, boolean forward) throws InterruptedException {
                        LateFactory holder = new LateFactory();
                        holder.action = new Idle();
                        Object gate = new Object();
                        Thread reader = new Thread(() -> {
                            Action selected = holder.action;
                            if (forward) holder.forwarded = selected;
                            selected.take();
                        });
                        Thread writer = new Thread(() -> holder.action = new Fresh(x, gate));
                        synchronized (gate) {
                            reader.start();
                            writer.start();
                            reader.join();
                        }
                    }
                }

                class ForwardArray {
                    volatile Object[] locks;
                    public static void main(int x) throws InterruptedException {
                        ForwardArray holder = new ForwardArray();
                        Object gate = new Object();
                        Thread relay = new Thread(() -> {
                            Object[] received = holder.locks;
                            if (received == null) return;
                            Thread child = new Thread(() -> { synchronized (received[0]) {} });
                            child.start();
                            try { child.join(); } catch (InterruptedException ignored) {}
                        });
                        synchronized (gate) {
                            relay.start();
                            new Thread(() -> holder.locks = new Object[]{ x == 9 ? gate : new Object() }).start();
                            relay.join();
                        }
                    }
                }

                class TooLate {
                    public static void main(String[] args) throws InterruptedException {
                        Box box = new Box();
                        Object gate = new Object();
                        box.slot = new Object();
                        Thread reader = new Thread(() -> { synchronized (box.slot) {} });
                        synchronized (gate) {
                            reader.start();
                            reader.join();
                            box.slot = gate;
                        }
                    }
                }

                class Replacement {
                    Object value = new Object();
                    synchronized void replace() {
                        if (value != null) value = new Object();
                    }
                    public static void main(String[] args) throws InterruptedException {
                        Replacement box = new Replacement();
                        Thread a = new Thread(() -> box.replace());
                        Thread b = new Thread(() -> box.replace());
                        a.start(); b.start(); a.join(); b.join();
                    }
                }

                class Nested {
                    Object choice;
                    synchronized Object read() { return choice; }
                    Object lookup() { return read(); }
                    public static void main(int x) throws InterruptedException {
                        Nested box = new Nested();
                        Object gate = new Object();
                        Thread reader = new Thread(() -> {
                            Object selected = box.lookup();
                            if (selected instanceof Action action) action.take();
                            synchronized (box) {}
                        });
                        synchronized (gate) {
                            synchronized (box) {
                                reader.start();
                                if (x != 0) box.choice = new Fresh(x, gate);
                            }
                            reader.join();
                        }
                    }
                }

                class Command {
                    public static void main(String[] args) throws InterruptedException {
                        Object gate = new Object();
                        Thread worker = new Thread(() -> {
                            String text;
                            synchronized (args) { text = args[0]; }
                            if (Integer.parseInt(text) == 42) synchronized (gate) {}
                        });
                        synchronized (gate) {
                            synchronized (args) {
                                worker.start(); args[0] = args[1];
                            }
                            worker.join();
                        }
                    }
                }

                class Nullable {
                    public static void main(int mode, boolean guarded) throws InterruptedException {
                        Box box = new Box();
                        box.slot = new Object();
                        Thread writer = new Thread(() -> { if (mode == 0) box.slot = null; });
                        writer.start();
                        writer.join();
                        Object selected = box.slot;
                        if (selected == null && guarded) return;
                        synchronized (selected) {}
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-classpath", classes.toString(),
                "-d", classes.toString(), source.toString()));
    }

    private static Program entry(String name) {
        return TaiEFrontend.load(classes, "heapcases." + name);
    }

    private static Analyzer.Result check(Program p, Map<Integer, Integer> fixed, Analyzer.Status expected) {
        var r = Analyzer.analyzeShared(p, Bounds.DEFAULT, fixed, 10_000);
        assertEquals(expected, r.status(), r.reason());
        if (expected == DEADLOCK) {
            assertNotNull(r.witness());
            assertEquals(2, r.waits().size());
            assertTrue(r.waits().stream().anyMatch(w -> w.request().kind() == JOIN && w.owner() == 1));
            assertTrue(r.waits().stream().anyMatch(w -> w.request().kind() == REQUIRE && w.owner() == 0));
        } else assertNull(r.witness());
        return r;
    }

    private static Candidate.Step source(Analyzer.Result r, Candidate.Step read) {
        var access = r.shared().accesses().get(read.eventId());
        var prefix = r.witness().prefix();
        var write = prefix.stream().filter(s -> s.eventId() == access.source()).findFirst().orElseThrow();
        assertEquals(WRITE, write.kind());
        assertEquals(read.arg(), write.arg());
        assertEquals(access.location(), r.shared().accesses().get(write.eventId()).location());
        assertTrue(prefix.indexOf(write) < prefix.indexOf(read));
        return write;
    }

    @Test
    void twoReadsOfOneReferenceCanSeeASwitchButCannotGoBackwards() {
        var p = entry("Monotone");
        var r = check(p, Map.of(), DEADLOCK);
        var w = r.witness();
        assertEquals(List.of(0), w.inputs());
        var reads = w.prefix().stream().filter(s -> s.kind() == READ).toList();
        assertEquals(2, reads.size());
        assertNotEquals(reads.get(0).arg(), reads.get(1).arg());
        var first = source(r, reads.get(0));
        var second = source(r, reads.get(1));
        assertNotEquals(first.eventId(), second.eventId());
        assertTrue(w.prefix().indexOf(reads.get(0)) < w.prefix().indexOf(second));
        check(p, Map.of(0, 1), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void replayRecomputesTheReferenceAtTheExactArrayIndex() {
        var p = entry("SymbolicIndex");
        var r = check(p, Map.of(), DEADLOCK);
        var w = r.witness();
        int index = w.inputs().get(0);
        assertEquals(0, index & 1);
        var read = w.prefix().stream().filter(s -> s.kind() == READ && s.tid() == 1)
                .findFirst().orElseThrow();
        assertEquals(0, source(r, read).tid());
        var graph = p.javaExpansion().sharedBuilder().build(Bounds.DEFAULT, Map.of(), () -> {}).slice();
        assertEquals(2, SharedReplay.check(graph, Bounds.DEFAULT, w).waits().size());
        // Moving the identical store to the other element must invalidate
        // the certificate, even though the smashed array name is unchanged.
        assertThrows(IllegalArgumentException.class, () -> SharedReplay.check(graph, Bounds.DEFAULT,
                new Candidate(List.of(index ^ 1), w.prefix(), w.cycle())));
        var forged = new ArrayList<>(w.prefix());
        forged.set(forged.indexOf(read), new Candidate.Step(read.tid(), READ, read.site(), 0, read.eventId()));
        assertThrows(IllegalArgumentException.class, () -> SharedReplay.check(graph, Bounds.DEFAULT,
                new Candidate(w.inputs(), forged, w.cycle())));
        check(p, Map.of(0, 1), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void aLaterSiblingPublishesANewImplementationWithItsConstructorState() {
        var p = entry("LateFactory");
        // Forwarding the reference must not replace the producer's constructor
        // writes with the receiving thread's empty local snapshot.
        for (int forward : List.of(0, 1)) {
            var r = check(p, Map.of(1, forward), DEADLOCK);
            var w = r.witness();
            assertEquals(List.of(73, forward), w.inputs());
            assertTrue(w.cycle().stream().anyMatch(s -> s.kind() == REQUIRE
                    && s.site().method().contains("Fresh: void take()")));
            var read = w.prefix().stream().filter(s -> s.kind() == READ && s.tid() == 1)
                    .findFirst().orElseThrow();
            assertEquals(2, source(r, read).tid());
        }
        check(p, Map.of(0, 74), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void aChildCanReadTheArrayInitializedByItsParentsSibling() {
        var p = entry("ForwardArray");
        var r = Analyzer.analyzeShared(p, Bounds.DEFAULT, Map.of(), 10_000);
        assertEquals(DEADLOCK, r.status(), r.reason());
        assertEquals(List.of(9), r.witness().inputs());
        assertEquals(3, r.waits().size());
        assertEquals(2, r.waits().stream().filter(w -> w.request().kind() == JOIN).count());
        assertTrue(r.waits().stream().anyMatch(w -> w.request().kind() == REQUIRE && w.owner() == 0));
        check(p, Map.of(0, 10), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void aReferenceStoreAfterJoinCannotSupplyTheJoinedThreadsLock() {
        check(entry("TooLate"), Map.of(), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void replacementCannotInventObjectsThatDependOnTheirOwnRead() {
        var r = check(entry("Replacement"), Map.of(), NO_DEADLOCK_WITHIN_BOUNDS);
        assertTrue(r.graph().events().size() < 100);
    }

    @Test
    void resumeNestedSynchronizedReturnsWithTheSelectedReceiver() {
        var p = entry("Nested");
        var r = check(p, Map.of(), DEADLOCK);
        assertEquals(List.of(73), r.witness().inputs());
        var steps = r.witness().prefix().stream().filter(s -> s.tid() == 1).toList();
        assertTrue(steps.stream().anyMatch(s -> s.kind() == RELEASE && s.site().method().contains(" read()")));
        check(p, Map.of(0, 0), NO_DEADLOCK_WITHIN_BOUNDS);
        check(p, Map.of(0, 72), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void replacementOfArgumentArrayElementUsesTheNewStringIdentity() {
        var p = TaiEFrontend.loadShared(classes, "heapcases.Command", 2);
        assertEquals(List.of(23, 42), check(p, Map.of(0, 23), DEADLOCK).witness().inputs());
        check(p, Map.of(0, 42, 1, 1), NO_DEADLOCK_WITHIN_BOUNDS);
    }

    @Test
    void onlyAReachableNullDereferencePreventsANegativeConclusion() {
        var p = entry("Nullable");
        check(p, Map.of(1, 1), NO_DEADLOCK_WITHIN_BOUNDS);
        check(p, Map.of(0, 1, 1, 0), NO_DEADLOCK_WITHIN_BOUNDS);
        var gap = check(p, Map.of(0, 0, 1, 0), UNKNOWN);
        assertTrue(gap.reason().contains("null"), gap.reason());
    }
}
