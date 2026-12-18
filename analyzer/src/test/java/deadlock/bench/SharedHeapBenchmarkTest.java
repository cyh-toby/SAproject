package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.model.Event.Kind.JOIN;
import static deadlock.model.Event.Kind.READ;
import static org.junit.jupiter.api.Assertions.*;

/** Each positive case must expose its unique CLI input and a replayed cross-thread read. */
@Isolated("Tai-e uses a global World")
class SharedHeapBenchmarkTest {
    private static final Path ROOT = Path.of(System.getProperty("benchmarks.dir"), "heap");
    @TempDir static Path classes;

    private record Query(String name, Analyzer.Status expected, int cycle, Integer input, boolean fixed) {
        @Override public String toString() {
            return name + (fixed ? " input=" + input : " symbolic");
        }
    }

    private static List<Query> manifest(boolean fixed) throws IOException {
        var lines = Files.readAllLines(ROOT.resolve(fixed ? "fixed.tsv" : "cases.tsv"));
        assertEquals("class\texpected\tcycle\tinputs", lines.get(0));
        return lines.stream().skip(1).map(line -> {
            var row = line.split("\t");
            assertEquals(4, row.length, line);
            return new Query(row[0], Analyzer.Status.valueOf(row[1]), Integer.parseInt(row[2]),
                    row[3].equals("-") ? null : Integer.valueOf(row[3]), fixed);
        }).toList();
    }

    @BeforeAll
    static void compile() throws IOException {
        var names = manifest(false).stream().map(Query::name).sorted().toList();
        try (var files = Files.list(ROOT)) {
            assertEquals(files.map(p -> p.getFileName().toString()).filter(s -> s.endsWith(".java")).sorted().toList(),
                    names.stream().map(s -> s + ".java").toList(), "Label every source exactly once");
        }
        var fixed = manifest(true);
        assertEquals(names, fixed.stream().map(Query::name).distinct().sorted().toList());
        for (var name : names) {
            assertEquals(2, fixed.stream().filter(q -> q.name.equals(name)).map(Query::input).distinct().count(), name);
        }
        var args = new ArrayList<>(List.of("-proc:none", "-g", "--release", "17", "-encoding", "UTF-8",
                "-classpath", classes.toString(), "-d", classes.toString()));
        names.forEach(name -> args.add(ROOT.resolve(name + ".java").toString()));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));
    }

    static Stream<Query> queries() throws IOException {
        return Stream.concat(manifest(false).stream(), manifest(true).stream());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("queries")
    void checkSharedHeap(Query query) {
        var program = TaiEFrontend.loadShared(classes, query.name, -1);
        assertEquals(1, program.javaExpansion().inputs().size());
        Map<Integer, Integer> fixed = query.fixed ? Map.of(0, query.input) : Map.of();
        var result = Analyzer.analyzeShared(program, Bounds.DEFAULT, fixed, 10_000);
        assertEquals(query.expected, result.status(), result.reason());
        assertNotNull(result.shared());
        assertEquals(query.cycle, result.waits().size());
        var witness = result.witness();
        if (query.expected != DEADLOCK) {
            assertNull(witness);
            return;
        }
        assertNotNull(witness);
        assertEquals(List.of(query.input), witness.inputs());
        assertEquals(query.cycle, witness.cycle().stream().map(Candidate.Step::tid).distinct().count());
        assertEquals(query.name.equals("DispatchSwitch") ? 0 : 1,
                witness.cycle().stream().filter(step -> step.kind() == JOIN).count());
        var events = result.graph().events();
        assertTrue(witness.prefix().stream().filter(step -> step.kind() == READ).anyMatch(step -> {
            var source = result.shared().accesses().get(step.eventId()).source();
            return source >= 0 && events.get(source).tid() != step.tid();
        }), "The cycle needs a value supplied by another thread");
    }
}
