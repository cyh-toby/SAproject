import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Event;
import deadlock.model.Program;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static deadlock.Analyzer.Status.UNKNOWN;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exercise the source marker on shapes that cannot always be inferred from bytecode. */
class MarkedLoopTest {
    private static Map<String, Program.Method> methods;

    @BeforeAll
    static void compile(@TempDir Path dir) throws IOException {
        var source = """
                package sample;
                class Sync { static native void lock_require(int k); }
                class LoopBody { static native void enter(); }
                class Cases {
                    static void self(int id) {
                        Sync.lock_require(id);
                        Sync.lock_require(id);
                    }
                    static void unbraced(int x) {
                        int i = 0;
                        while (i < x) i++;
                        self(i);
                    }
                    static void noBackEdge(int x) {
                        while (x > 0) break;
                        self(x);
                    }
                    static void folded(int x) {
                        do ++x; while (false);
                        self(x);
                    }
                    static void nested(int x) {
                        int count = 0;
                        for (int i = 0; i < 2; i++)
                            for (int j = 0; j < x; j++)
                                ++count;
                        self(count);
                    }
                    static void labeled(int x) {
                        int i = 0;
                        outer: while (i < x) {
                            ++i;
                            while (true) {
                                if (i < x) continue outer;
                                break;
                            }
                        }
                        self(i);
                    }
                    static void disjunction(int x) {
                        int i = 0;
                        do ++i; while (i < 2 || i < x);
                        self(i);
                    }
                    static void sameHeader(int x) {
                        int i = 0;
                        do do ++i; while (i < 2); while (i < x);
                        self(i);
                    }
                    static void unrelated(int x) {
                        LoopBody.enter();
                        self(x);
                    }
                }
                """;
        var file = Files.writeString(dir.resolve("Cases.java"), source);
        var classes = dir.resolve("classes");
        MarkLoops.compile(classes, List.of(file));
        assertEquals(source, Files.readString(file));
        methods = TaiEFrontend.load(classes, "<sample.Cases: void unbraced(int)>").methods();
    }

    private static Analyzer.Result check(String name, int x, int budget) {
        var program = new Program("<sample.Cases: void " + name + "(int)>", methods);
        return Analyzer.analyze(program, new Bounds(4, budget, 3, 16), Map.of(0, x), 5_000);
    }

    @ParameterizedTest
    @CsvSource({"unbraced,4,4", "noBackEdge,1,1", "folded,0,1", "nested,1,4", "labeled,2,4",
            "disjunction,4,4", "sameHeader,4,7"})
    void chargesExactlyOneIterationPerEnteredBody(String name, int x, int entries) {
        var tooFew = check(name, x, entries - 1);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, tooFew.status(), tooFew.reason());
        var exact = check(name, x, entries);
        assertEquals(DEADLOCK, exact.status(), exact.reason());
        var markers = exact.witness().prefix().stream().filter(e -> e.kind() == Event.Kind.ITER).toList();
        assertEquals(entries, markers.size());
        assertTrue(markers.stream().allMatch(e -> e.site().line() > 0));
    }

    @Test
    void aFalsePreconditionConsumesNoBudget() {
        assertEquals(DEADLOCK, check("noBackEdge", 0, 0).status());
        assertEquals(DEADLOCK, check("unbraced", 0, 0).status());
    }

    @Test
    void unrelatedNativeMethodWithSameSimpleNameIsNotAMarker() {
        assertEquals(UNKNOWN, check("unrelated", 1, 4).status());
    }
}
