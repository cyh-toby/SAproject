package deadlock;

import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Program;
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

/** Check hand-derived inputs, thread identity and replayed waits in each input region. */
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

    @ParameterizedTest(name = "{0}({1},{2})")
    @CsvSource({
            "reorder,11,-13", "joinTarget,4,6", "nested,7,19", "loopSites,2,3", "interned,5,9",
            "explicit,4,7", "beforeStore,8,7", "interfering,8,7", "arrayAlias,1,1",
            "privateLocks,1,1", "disjointGuards,1,7", "afterReader,8,7"
    })
    void compareInputRegionsAndReplay(String name, int x, int y) {
        var program = entry(name);
        var inputs = List.of(x, y);
        // Each row has one candidate pair (x,y) and two negative controls.
        // For arrayAlias, (1,1) represents all positive equal-parity pairs.
        for (var fixed : List.of(Map.<Integer, Integer>of(), Map.of(0, x), Map.of(1, y),
                Map.of(0, x, 1, y), Map.of(0, 0, 1, y), Map.of(0, x, 1, 0), Map.of(0, 0, 1, 0))) {
            boolean enabled = !fixed.containsValue(0);
            var expected = switch (name) {
                case "privateLocks", "disjointGuards", "afterReader", "arrayAlias" -> NO_DEADLOCK_WITHIN_BOUNDS;
                default -> enabled ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS;
            };
            String label = name + " " + fixed;
            var result = Analyzer.analyze(program, DEFAULT, fixed, 10_000);
            assertEquals(expected, result.status(), label + " " + result.reason());
            if (expected == DEADLOCK) {
                var witness = result.witness();
                assertEquals(inputs, witness.inputs(), label);
                assertEquals(2, witness.cycle().stream().map(s -> s.tid()).distinct().count(), label);
                assertEquals(name.equals("joinTarget"), witness.cycle().stream().anyMatch(s -> s.kind() == JOIN));
                assertEquals(2, result.waits().size(), label);
                for (var wait : result.waits()) {
                    assertTrue(witness.cycle().contains(wait.request()), label);
                    assertNotEquals(wait.request().tid(), wait.owner(), label);
                }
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
        // Only two parents and their two potential children are needed for 36 x 36 paths.
        assertEquals(5, result.graph().threadCount());
    }
}
