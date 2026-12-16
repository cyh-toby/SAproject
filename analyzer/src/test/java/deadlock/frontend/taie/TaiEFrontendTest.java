package deadlock.frontend.taie;

import deadlock.model.Program.Insn;
import deadlock.model.Program.Op;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TaiEFrontendTest {
    @Test
    void inspectsJ1WithoutExecutingItsNativeMethods() {
        var classes = Path.of(System.getProperty("subjects.dir"));
        var method = TaiEFrontend.inspect(classes, "<Demo: void main(int)>");

        assertTrue(method.cfgNodes() >= method.calls().size() + 2); // entry and exit
        assertTrue(method.calls().stream().allMatch(c -> c.line() > 0));
        assertEquals(List.of(
                "<Sync: void lock_require(int)>",
                "method reference <Demo: void worker(int)>",
                "<Sync: int thread_create(Sync$Target,int)>",
                "<Sync: void thread_join(int)>",
                "<Sync: void lock_release(int)>"
        ), method.calls().stream().map(TaiEFrontend.CallSite::description).toList());
    }

    @Test
    void preservesJ1LockReferenceArgumentsAndJoinHandle() {
        var classes = Path.of(System.getProperty("subjects.dir"));
        var main = TaiEFrontend.load(classes, "<Demo: void main(int)>");
        var worker = TaiEFrontend.load(classes, "<Demo: void worker(int)>");
        var method = main.methods().get(main.entry());
        var code = method.code();
        assertEquals(List.of(Op.CONST, Op.REQUIRE, Op.REF, Op.CREATE, Op.JOIN, Op.RELEASE, Op.RETURN),
                code.stream().map(Insn::op).toList());
        assertEquals(1, code.get(0).value());
        assertEquals(List.of(code.get(0).dst()), code.get(1).args());
        assertEquals(code.get(1).args(), code.get(5).args());
        assertEquals(worker.entry(), code.get(2).target());
        assertSame(worker.methods().get(worker.entry()), main.methods().get(worker.entry()));
        assertEquals(List.of(code.get(2).dst(), method.params().get(0).slot()), code.get(3).args());
        assertEquals(List.of(code.get(3).dst()), code.get(4).args());
    }

    @Test
    void identifiesLoopEntriesAndStaticLambdaCaptures(@TempDir Path dir) throws IOException {
        var source = Files.writeString(dir.resolve("Cases.java"), """
                package fixture;
                class Sync {
                    interface Target { void run(int i); }
                    static native int thread_create(Target entry, int i);
                    static native void lock_require(int id);
                }
                class Cases {
                    static int shared;
                    static void capture(boolean b, int x) {
                        int lock = b ? x : 1;
                        Sync.thread_create(i -> Sync.lock_require(lock + i), x);
                    }
                    static void nested(int n) {
                        for (int i = 0; i < n; i++) {
                            int j = 0;
                            while (j < i) {
                                if (++j == 1) continue;
                                if (j == 3) break;
                                Sync.lock_require(j);
                            }
                        }
                    }
                    static void bottom(int n) {
                        do { Sync.lock_require(n); --n; } while (n > 0);
                    }
                    static void earlyBreak(int n) {
                        for (int i = 0; i < n; i++) {
                            if (i == 0) break;
                            Sync.lock_require(i);
                        }
                    }
                    static void lastBreak(int n) {
                        while (n > 0) {
                            --n;
                            if (n == 1) break;
                        }
                    }
                    static void lastContinue(int n) {
                        while (n > 0) {
                            --n;
                            if (n == 1) continue;
                        }
                    }
                    static void lastGuard(int n) {
                        while (n > 0) {
                            --n;
                            if (n == 1) Sync.lock_require(n);
                        }
                    }
                    static void shortCircuit(int x) {
                        int i = 0;
                        while (i < 10 && (i < 4 || x > 0)) i++;
                        Sync.lock_require(1);
                    }
                    static void unsupported() { Sync.lock_require(shared); }
                    static native void lock_require(int i);
                    static void unrelated() { lock_require(1); }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-g", "--release", "17", "-d", dir.toString(), source.toString()));
        var program = TaiEFrontend.load(dir, "<fixture.Cases: void capture(boolean,int)>");
        var methods = program.methods();
        var capture = methods.get(program.entry());
        assertTrue(capture.params().get(0).bool());
        var ref = capture.code().stream().filter(i -> i.op() == Op.REF).findFirst().orElseThrow();
        assertEquals(1, ref.args().size());
        assertEquals(2, methods.get(ref.target()).params().size());
        assertTrue(capture.code().stream().anyMatch(i -> i.op() == Op.CREATE));

        var nested = methods.get("<fixture.Cases: void nested(int)>").code();
        var tests = nested.stream().filter(i -> i.op() == Op.IF_GE).toList();
        assertEquals(2, tests.size());
        assertEquals(2, nested.stream().filter(i -> i.op() == Op.ITER).count());
        for (var test : tests) {
            assertEquals(Op.ITER, nested.get(test.next()).op());
            assertNotEquals(Op.ITER, nested.get(test.jump()).op());
        }

        for (String name : List.of("earlyBreak", "lastBreak", "lastContinue", "lastGuard")) {
            var loop = methods.get("<fixture.Cases: void " + name + "(int)>").code();
            assertEquals(1, loop.stream().filter(i -> i.op() == Op.ITER).count(), name);
            var test = loop.stream().filter(i -> i.op().name().startsWith("IF_")).findFirst().orElseThrow();
            assertEquals(Op.ITER, loop.get(test.next()).op(), name);
            assertEquals(Op.RETURN, loop.get(test.jump()).op(), name);
        }

        var compound = methods.get("<fixture.Cases: void shortCircuit(int)>").code();
        var guards = compound.stream().filter(i -> i.op().name().startsWith("IF_")).toList();
        assertEquals(3, guards.size());
        assertEquals(guards.get(0).jump(), guards.get(2).jump());
        assertEquals(Op.REQUIRE, compound.get(guards.get(2).jump()).op());
        assertEquals(guards.get(1).jump(), guards.get(2).next());
        assertEquals(Op.ITER, compound.get(guards.get(2).next()).op());
        assertEquals(1, compound.stream().filter(i -> i.op() == Op.ITER).count());

        var bottom = methods.get("<fixture.Cases: void bottom(int)>");
        var code = bottom.code();
        var latch = code.stream().filter(i -> i.op() == Op.IF_GT).findFirst().orElseThrow();
        assertEquals(Op.ITER, code.get(latch.jump()).op());
        assertEquals(Op.REQUIRE, code.get(latch.jump() + 1).op());
        assertEquals(bottom.params().get(0).slot(),
                code.stream().filter(i -> i.op() == Op.ADD).findFirst().orElseThrow().dst());
        for (String method : List.of("unsupported", "unrelated")) {
            assertTrue(methods.get("<fixture.Cases: void " + method + "()>").code().stream()
                    .anyMatch(i -> i.op() == Op.UNSUPPORTED));
        }
    }
}
