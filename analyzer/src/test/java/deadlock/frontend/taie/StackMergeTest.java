package deadlock.frontend.taie;

import deadlock.Analyzer;
import deadlock.model.Bounds;
import deadlock.model.Program;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static org.junit.jupiter.api.Assertions.*;

class StackMergeTest {
    @Test
    void snapshotsBothPredecessorsWithoutChangingHandlesOrBooleans(@TempDir Path dir) throws IOException {
        var file = Files.writeString(dir.resolve("StackCases.java"), """
                class Sync {
                    interface Target { void run(int x); }
                    static native void lock_require(int id);
                    static native void lock_release(int id);
                    static native int thread_create(Target worker, int arg);
                    static native void thread_join(int tid);
                }
                class StackCases {
                    static void self() { Sync.lock_require(1); Sync.lock_require(1); }
                    static int calc(int x) {
                        int y = 0;
                        if (x > 0) y = (x < 5 ? x : --x) + x++;
                        return x + y;
                    }
                    static void pre(int x) { if (calc(x) == 4) self(); }
                    static void post(int x) {
                        int y = 0;
                        if (x > 0) y = (x < 5 ? x++ : x--) + x++;
                        if (x + y == 6 || x + y == 14) self();
                    }
                    static void assigned(int x) {
                        int y = 0, a = 0, b = 0;
                        if (x > 0) y = (x < 5 ? (a = x) : (b = x)) + x++;
                        if (x + y + a + b == 5) self();
                    }
                    static void check(boolean flag) { if (flag) self(); }
                    static void bool(int x) {
                        boolean a = x > 0, b = x == 0;
                        check(x < 0 ? a : b);
                    }
                    static void needLock(int x) { Sync.lock_require(1); Sync.lock_release(1); }
                    static void done(int x) {}
                    static void choose(int x) {
                        Sync.lock_require(1);
                        int blocked = Sync.thread_create(StackCases::needLock, x);
                        int free = Sync.thread_create(StackCases::done, x);
                        Sync.thread_join(x > 0 ? blocked : free);
                        Sync.lock_release(1);
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "--release", "17", "-g", "-d", dir.toString(), file.toString()));
        Path binary = dir.resolve("StackCases.class");
        byte[] original = Files.readAllBytes(binary);
        var pre = load(dir, "pre");
        var symbolic = Analyzer.analyze(pre, Bounds.DEFAULT);
        assertEquals(DEADLOCK, symbolic.status(), symbolic.reason());
        assertEquals(1, symbolic.witness().inputs().get(0));
        verify(pre, 1, true);
        verify(pre, 5, false);
        var post = load(dir, "post");
        verify(post, 1, true);
        verify(post, 5, true);
        verify(post, 2, false);
        var assigned = load(dir, "assigned");
        verify(assigned, 1, true);
        verify(assigned, 5, false);
        var bool = load(dir, "bool");
        verify(bool, 0, true);
        verify(bool, -1, false);
        var choose = load(dir, "choose");
        verify(choose, 1, true);
        verify(choose, 0, false);
        var merged = Analyzer.analyze(choose, Bounds.DEFAULT);
        assertEquals(DEADLOCK, merged.status(), merged.reason());
        assertTrue(merged.witness().inputs().get(0) > 0);
        assertArrayEquals(original, Files.readAllBytes(binary));
    }

    private static Program load(Path dir, String name) {
        return TaiEFrontend.load(dir, "<StackCases: void " + name + "(int)>");
    }

    private static void verify(Program program, int x, boolean expected) {
        var result = Analyzer.analyze(program, Bounds.DEFAULT, Map.of(0, x), 10_000);
        assertEquals(expected ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS, result.status(),
                program.entry() + ", x=" + x + " " + result.reason());
    }
}
