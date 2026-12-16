package deadlock.frontend.taie;

import deadlock.Analyzer;
import deadlock.model.Bounds;
import deadlock.model.Event;
import deadlock.model.Program;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static deadlock.Analyzer.Status.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Regression tests on ordinary javac bytecode without source-level loop annotations. */
class LoopBoundaryTest {
    private static Map<String, Program.Method> methods;

    @BeforeAll
    static void compile(@TempDir Path classes) throws IOException {
        var file = Files.writeString(classes.resolve("Loops.java"), """
                class Sync {
                    static native void lock_require(int k);
                }
                class Loops {
                    static void self(int k) {
                        Sync.lock_require(k);
                        Sync.lock_require(k);
                    }
                    static void early(int x) {
                        int i = 0;
                        while (i < x) {
                            ++i;
                            if (i == 5) return;
                        }
                        self(i);
                    }
                    static int count(int x) {
                        int i = 0;
                        while (i < x) {
                            ++i;
                            if (i == 5) return i + 1;
                        }
                        return i;
                    }
                    static void value(int x) { self(count(x)); }
                    static void ternary(int x) {
                        int i = 0;
                        while ((i < 2 ? i : i + 1) < x) ++i;
                        self(i);
                    }
                    static void compound(int x) {
                        int i = 0;
                        while (i < 10 && ((i < x && i < 4) || (i < 2 && i < 5))) ++i;
                        self(i);
                    }
                    static void bottom(int x) {
                        int i = 0;
                        do { i++; } while (i < x && (i < 2 || i == 2 || i == 3));
                        self(i);
                    }
                    static void breaks(int x) {
                        int i = 0;
                        while (i < x) {
                            if (i >= 4 || x == 1 || x == 3) break;
                            ++i;
                        }
                        self(i);
                    }
                    static void wrapped(int x) {
                        int i = 0;
                        while (i < x) {
                            if (i >= 4
                                    || x == 1
                                    || x == 3) break;
                            ++i;
                        }
                        self(i);
                    }
                    static void disjunction(int x) {
                        int i = 0;
                        do { ++i; } while (i < 2 || i < x);
                        self(i);
                    }
                    static void sameHeader(int x) {
                        int i = 0;
                        do { do { ++i; } while (i < 2); } while (i < x);
                        self(i);
                    }
                    static void ambiguousBreak(int x) {
                        int i = 0;
                        while (true) {
                            if (i == x || i >= 6) break;
                            ++i;
                        }
                        self(i);
                    }
                }
                """);
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-d", classes.toString(), file.toString()));
        methods = TaiEFrontend.load(classes, "<Loops: void early(int)>").methods();
    }

    private static Analyzer.Result analyze(String method, int x, int iterations) {
        var program = new Program("<Loops: void " + method + "(int)>", methods);
        return Analyzer.analyze(program, new Bounds(4, iterations, 3, 16), Map.of(0, x), 5_000);
    }

    @ParameterizedTest
    @CsvSource({"early,4,4", "value,4,4", "ternary,5,4", "compound,0,2", "bottom,4,4",
            "breaks,5,5", "wrapped,5,5"})
    void reachesTheSelfWaitOnlyAtTheCorrectBudget(String method, int input, int entries) {
        var cut = analyze(method, input, entries - 1);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, cut.status(), cut.reason());
        var reached = analyze(method, input, entries);
        assertEquals(DEADLOCK, reached.status(), reached.reason());
        assertEquals(entries, reached.witness().prefix().stream().filter(s -> s.kind() == Event.Kind.ITER).count());
    }

    @Test
    void doesNotChargeForAnInitiallyFalseTest() {
        assertEquals(DEADLOCK, analyze("early", 0, 0).status());
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, analyze("early", 5, 5).status());
    }

    @ParameterizedTest
    @ValueSource(strings = {"disjunction", "sameHeader", "ambiguousBreak"})
    void reportsAnAmbiguousBoundaryInsteadOfGuessing(String name) {
        var result = analyze(name, 4, 4);
        assertEquals(UNKNOWN, result.status());
        assertTrue(result.reason().contains("ambiguous"), result.reason());
    }
}
