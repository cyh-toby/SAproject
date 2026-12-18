package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Expr;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Stream;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** An early prefix may certify a cycle, but only the complete trace can exclude one. */
@Isolated("Tai-e uses a global World")
class PrefixOptimizationTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() throws IOException {
        // Keep both worker traces long without consuming any loop budget or
        // increasing the number of contended locks in the fallback query.
        var source = Files.writeString(classes.resolve("Cases.java"), """
                package prefix;
                class Work {
                    static void pair(Object first, Object second) {
                        synchronized (first) {
                            synchronized (first) { synchronized (second) {} }
                        }
                    }
                    static void local() {
                        %s
                    }
                }
                class Early {
                    public static void main(String[] args) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> { Work.pair(a, b); Work.local(); }).start();
                        new Thread(() -> { Work.pair(b, a); Work.local(); }).start();
                    }
                }
                class Late {
                    public static void main(String[] args) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> { Work.local(); Work.pair(a, b); }).start();
                        new Thread(() -> { Work.local(); Work.pair(b, a); }).start();
                    }
                }
                class Gap {
                    public static void main(String[] args) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> {
                            Work.pair(a, b);
                            Work.local();
                            synchronized (a) {
                                try { a.wait(1L); } catch (InterruptedException ignored) {}
                            }
                        }).start();
                        new Thread(() -> { Work.pair(a, b); Work.local(); }).start();
                    }
                }
                class Reuse {
                    public static void main(String[] args) {
                        Object a = new Object(), b = new Object();
                        new Thread(() -> {
                            Work.pair(a, b);
                            Work.local();
                            Work.pair(a, b);
                        }).start();
                        new Thread(() -> {
                            Work.pair(a, b);
                            Work.local();
                            Work.pair(a, b);
                        }).start();
                    }
                }
                """.formatted("synchronized (new Object()) {}\n".repeat(16)));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-classpath", classes.toString(),
                "-d", classes.toString(), source.toString()));
    }

    private static Analyzer.Result analyze(String name, boolean shared, Analyzer.Status expected) {
        var program = TaiEFrontend.load(classes, "prefix." + name);
        var result = shared
                ? Analyzer.analyzeShared(program, Bounds.DEFAULT, Map.of(), 10_000)
                : Analyzer.analyze(program, Bounds.DEFAULT, Map.of(), 10_000);
        assertEquals(expected, result.status(), result.reason());
        assertNotNull(result.graph(), result.reason());
        assertEquals(shared, result.shared() != null, result.reason());
        var events = result.graph().events();
        assertTrue(events.size() >= 64, "The full graph must be retained");
        assertTrue(events.stream().allMatch(e -> e.guard() == Expr.ONE && e.kind() != READ && e.kind() != WRITE));
        if (expected == DEADLOCK) {
            var witness = result.witness();
            assertNotNull(witness);
            assertEquals(2, result.waits().size());
            assertEquals(2, witness.cycle().stream().map(s -> s.tid()).distinct().count());
            assertTrue(witness.cycle().stream().allMatch(s -> s.kind() == REQUIRE));
            assertEquals(3, events.stream().filter(e -> e.kind() == EXIT).count());
            if (shared) {
                Stream.concat(witness.prefix().stream(), witness.cycle().stream()).forEach(s -> {
                    var event = events.get(s.eventId());
                    assertEquals(s.tid(), event.tid());
                    assertEquals(s.kind(), event.kind());
                    assertEquals(s.site(), event.site());
                });
            }
        } else {
            assertNull(result.witness());
        }
        return result;
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void earlyCycleStillRefersToTheFullGraph(boolean shared) {
        var r = analyze("Early", shared, DEADLOCK);
        assertEquals(2, r.witness().prefix().stream().filter(s -> s.kind() == REQUIRE).count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cycleAfterBothLocalPrefixesRequiresTheFullQuery(boolean shared) {
        var r = analyze("Late", shared, DEADLOCK);
        assertEquals(32, r.witness().prefix().stream().filter(s -> s.kind() == RELEASE).count());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reachableLateUnsupportedOperationRemainsUnknown(boolean shared) {
        var r = analyze("Gap", shared, UNKNOWN);
        assertTrue(r.reason().contains("wait"), r.reason());
        assertTrue(r.graph().events().stream().anyMatch(e -> e.kind() == CUT && e.unknown()));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reentryAndReacquisitionInTheSameOrderStaySafe(boolean shared) {
        var r = analyze("Reuse", shared, NO_DEADLOCK_WITHIN_BOUNDS);
        // Four calls take two different monitors each. Reentering the first
        // monitor in each call adds no new requirement or release.
        assertEquals(40, r.graph().events().stream().filter(e -> e.kind() == REQUIRE).count());
        assertEquals(40, r.graph().events().stream().filter(e -> e.kind() == RELEASE).count());
    }
}
