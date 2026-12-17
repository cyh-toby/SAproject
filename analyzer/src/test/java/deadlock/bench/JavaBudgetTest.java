package deadlock.bench;

import deadlock.frontend.taie.TaiEFrontend;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@Tag("benchmark")
class JavaBudgetTest extends BudgetAssertions {
    @BeforeAll
    void compile(@TempDir Path classes) throws IOException {
        var source = Files.writeString(classes.resolve("Workers.java"), """
                class Workers {
                    static void spend(int n) {
                        int i = 0;
                        while (i < n) i++;
                    }
                    static void acquire(int n, Object first, Object second) {
                        synchronized (first) {
                            spend(n);
                            synchronized (second) {}
                        }
                    }
                }
                class MixedBudget {
                    public static void main(int setup, int parent, int worker) throws InterruptedException {
                        Object gate = new Object();
                        new Thread(() -> Workers.spend(12)).start();
                        Thread ready = new Thread(() -> Workers.spend(setup));
                        ready.start();
                        Workers.spend(parent);
                        ready.join();
                        synchronized (gate) {
                            Thread child = new Thread(() -> {
                                Workers.spend(worker);
                                synchronized (gate) {}
                            });
                            child.start();
                            Workers.spend(parent);
                            child.join();
                        }
                    }
                }
                class PairBudget {
                    public static void main(int n, int mode) throws InterruptedException {
                        Object a = new Object(), b = new Object();
                        Thread first = new Thread(() -> Workers.acquire(n, a, b));
                        first.start();
                        if (mode == 1) first.join();
                        Workers.spend(1);
                        if (mode == 2) new Thread(() -> Workers.acquire(n, a, b)).start();
                        else new Thread(() -> Workers.acquire(n, b, a)).start();
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-classpath", classes.toString(),
                "-d", classes.toString(), source.toString()));
        mixed = TaiEFrontend.load(classes, "MixedBudget");
        pair = TaiEFrontend.load(classes, "PairBudget");
        assertNotNull(mixed.javaExpansion());
        assertNotNull(pair.javaExpansion());
    }
}
