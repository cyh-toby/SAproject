package deadlock.frontend.taie;

import deadlock.Analyzer;
import deadlock.model.Bounds;
import deadlock.model.Program;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import pascal.taie.World;
import pascal.taie.frontend.java.DeadlockWorldBuilder;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static org.junit.jupiter.api.Assertions.*;

@Isolated("Tai-e World is global")
class StandaloneWorldTest {
    @TempDir Path folder;

    private Path app(String name, int trigger) throws IOException {
        var dir = Files.createDirectories(folder.resolve(name));
        var source = Files.writeString(folder.resolve("Sample.java"), """
                package io.example;
                import java.util.concurrent.locks.Lock;
                import java.util.concurrent.locks.ReentrantLock;
                class Parent extends Thread {
                    final Lock gate;
                    Parent(Lock gate) { this.gate = gate; }
                    public void run() { gate.lock(); gate.unlock(); }
                }
                class Worker extends Parent {
                    Worker(Lock gate) { super(gate); }
                }
                public class Sample {
                    public static void main(int x) throws InterruptedException {
                        Lock gate = new ReentrantLock();
                        Thread worker = new Worker(gate);
                        if (x == %d) gate.lock();
                        worker.start();
                        worker.join();
                        if (x == %d) gate.unlock();
                    }
                }
                """.formatted(trigger, trigger));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "--release", "17", "-proc:none", "-g", "-d", dir.toString(), source.toString()));
        return dir;
    }

    private static void check(Program program, int value) {
        var light = Analyzer.analyze(program, Bounds.DEFAULT);
        var shared = Analyzer.analyzeShared(program, Bounds.DEFAULT);
        for (var result : List.of(light, shared)) {
            assertEquals(DEADLOCK, result.status(), result.reason());
            assertEquals(List.of(value), result.witness().inputs());
            assertEquals(2, result.waits().size());
        }
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS,
                Analyzer.analyze(program, Bounds.DEFAULT, Map.of(0, value + 1), 10000).status());
    }

    @Test
    void methodCacheAndTypesStayInTheirOwnWorld() throws IOException {
        var first = TaiEFrontend.load(app("first", 73), "io.example.Sample");
        check(first, 73);
        var world = World.get();
        assertEquals(DeadlockWorldBuilder.class, world.getOptions().getWorldBuilderClass());
        var hierarchy = world.getClassHierarchy();
        var list = hierarchy.getJREClass("java.util.ArrayList");
        assertNotNull(list);
        assertFalse(list.isApplication());
        assertSame(list, hierarchy.getClass("java.util.ArrayList"));
        assertTrue(hierarchy.isSubclass(hierarchy.getJREClass("java.util.List"), list));
        assertFalse(hierarchy.getJREClass("com.sun.source.tree.Tree").isPhantom());
        var second = TaiEFrontend.load(app("second", 31), "io.example.Sample");
        assertNotSame(world, World.get());
        check(second, 31);
        check(first, 73);
    }

    @Test
    void missingWorkerIsNeverResolvedAgainstAnEarlierApplication() throws IOException {
        var complete = app("present", 34);
        check(TaiEFrontend.load(complete, "io.example.Sample"), 34);
        var partial = app("missing", 34);
        Files.delete(partial.resolve("io/example/Worker.class"));
        var unresolved = TaiEFrontend.load(partial, "io.example.Sample");
        assertEquals(UNKNOWN, Analyzer.analyze(unresolved, Bounds.DEFAULT).status());
        assertEquals(UNKNOWN, Analyzer.analyzeShared(unresolved, Bounds.DEFAULT).status());
    }

    @Test
    void directoryWithSourceFilesRetainsCourseFrontendBehavior() throws IOException {
        var dir = app("mixed", 42);
        Files.copy(folder.resolve("Sample.java"),
                dir.resolve("io/example/Sample.java"));
        check(TaiEFrontend.load(dir, "io.example.Sample"), 42);
    }
}
