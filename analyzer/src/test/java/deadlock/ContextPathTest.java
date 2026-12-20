package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.replay.JavaReplay;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import javax.tools.ToolProvider;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.*;
import static deadlock.model.Bounds.DEFAULT;
import static deadlock.model.Event.Kind.JOIN;
import static org.junit.jupiter.api.Assertions.*;

/** Differential checks with hand-derived inputs and fresh, uncached replay. */
@Isolated("Tai-e uses a global World")
class ContextPathTest {
    @TempDir static Path classes;

    @BeforeAll
    static void compile() {
        var sources = Path.of(System.getProperty("benchmarks.dir"), "paths");
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-d", classes.toString(),
                sources.resolve("ContextPaths.java").toString(), sources.resolve("ContextGrid.java").toString()));
    }

    private static Program entry(String method) {
        return TaiEFrontend.load(classes, "<ContextPaths: void " + method + "(int,int)>");
    }

    private static Program uncached(Program program) {
        var p = program.javaExpansion();
        return new Program(program.entry(), Map.of(),
                new Program.JavaExpansion(p.inputs(), p.domain(), p.builder()::build));
    }

    @ParameterizedTest(name = "{0}({1},{2})")
    @CsvSource({
            "reorder,11,-13", "joinTarget,4,6", "nested,7,19", "loopSites,2,3", "interned,5,9",
            "explicit,4,7", "beforeStore,8,7", "interfering,8,7", "arrayAlias,1,1",
            "privateLocks,1,1", "disjointGuards,1,7", "afterReader,8,7"
    })
    void compareInputRegionsAndReplay(String name, int x, int y) {
        var program = entry(name);
        var reference = uncached(program);
        var inputs = List.of(x, y);
        // Each row has one candidate pair (x,y) and two negative controls.
        // For arrayAlias, (1,1) represents all positive equal-parity pairs.
        for (var fixed : List.of(Map.<Integer, Integer>of(), Map.of(0, x), Map.of(1, y),
                Map.of(0, x, 1, y), Map.of(0, 0, 1, y), Map.of(0, x, 1, 0), Map.of(0, 0, 1, 0))) {
            boolean enabled = !fixed.containsValue(0);
            var expected = switch (name) {
                case "privateLocks", "disjointGuards", "afterReader" -> NO_DEADLOCK_WITHIN_BOUNDS;
                case "arrayAlias", "interfering" -> enabled ? UNKNOWN : NO_DEADLOCK_WITHIN_BOUNDS;
                default -> enabled ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS;
            };
            String label = name + " " + fixed;
            var old = Analyzer.analyze(reference, DEFAULT, fixed, 10_000);
            var result = Analyzer.analyze(program, DEFAULT, fixed, 10_000);
            assertEquals(expected, old.status(), label + " reference " + old.reason());
            assertEquals(expected, result.status(), label + " light " + result.reason());
            if (expected == UNKNOWN) {
                assertTrue(result.reason().contains("shared"), label + " " + result.reason());
            }
            // The shared model can order the publication before the first
            // acquisition in interfering. The array program has no opposite order.
            var sharedExpected = expected != UNKNOWN ? expected
                    : name.equals("interfering") ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS;
            var shared = Analyzer.analyzeShared(program, DEFAULT, fixed, 10_000);
            assertEquals(sharedExpected, shared.status(), label + " shared " + shared.reason());
            if (sharedExpected == DEADLOCK) assertEquals(inputs, shared.witness().inputs(), label);
            if (expected == DEADLOCK) {
                var witness = result.witness();
                assertEquals(inputs, witness.inputs(), label);
                assertEquals(2, witness.cycle().stream().map(s -> s.tid()).distinct().count(), label);
                assertEquals(name.equals("joinTarget"), witness.cycle().stream().anyMatch(s -> s.kind() == JOIN));
                var path = reference.javaExpansion().builder().build(DEFAULT, Map.of(0, x, 1, y), inputs);
                assertSame(Expr.ONE, path.guard(), label);
                var graph = name.equals("beforeStore") ? path.beforeWrites() : path.graph();
                assertNotNull(graph, label);
                assertEquals(2, JavaReplay.check(graph, DEFAULT, witness).size(), label);
            }
        }
    }

    @Test
    void aPositiveButDistinctArrayIndexDoesNotInterfere() {
        var result = Analyzer.analyze(entry("arrayAlias"), DEFAULT, Map.of(0, 1, 1, 2), 10_000);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
    }

    @Test
    void dynamicChildrenAndPrivateWritesAvoidTheCartesianProduct() {
        var p = TaiEFrontend.load(classes, "ContextGrid");
        var result = Analyzer.analyze(p, DEFAULT, Map.of(), 30_000);
        assertEquals(NO_DEADLOCK_WITHIN_BOUNDS, result.status(), result.reason());
        // 36 choices per parent. The first seed covers both parents, and
        // each further seed must add at least one previously uncovered path.
        assertTrue(result.javaPaths() <= 1 + 2 * 35, "seeds: " + result.javaPaths());
    }
}
