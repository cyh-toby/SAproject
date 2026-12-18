package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Event;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.smt.SolverBatch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import javax.tools.ToolProvider;
import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static deadlock.Analyzer.Status.*;
import static deadlock.bench.ScheduleOracle.*;
import static org.junit.jupiter.api.Assertions.*;

/** Analyze only unmodified Java sources. The target threads are never run in this test JVM. */
@Isolated("One Tai-e World per compiled corpus")
@Tag("benchmark")
class JavaBenchmarkTest {
    private static final Path ROOT = Path.of(System.getProperty("benchmarks.dir"));
    private static final String HEADER = "class\tfamily\tquery\texpected\tactual\tcycle\tinputs\tpaths\tstates"
            + "\tanalysis_us\tsmt_us\tverified\treason\n";
    @TempDir Path temp;

    private Path output() throws IOException {
        return Files.createDirectories(Path.of(System.getProperty("deadlock.bench.output", temp.toString())));
    }

    private Path compile(List<Path> sources) throws IOException {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var classes = Files.createDirectory(temp.resolve("classes"));
        for (var file : sources) {
            String source = Files.readString(file);
            assertFalse(source.contains("Sync.") || source.contains(" native "), file.toString());
        }
        try (var files = compiler.getStandardFileManager(null, null, null)) {
            var options = List.of("-proc:none", "-g", "--release", "17", "-encoding", "UTF-8",
                    "-classpath", classes.toString(), "-d", classes.toString());
            assertTrue(compiler.getTask(null, files, null, options, null,
                    files.getJavaFileObjectsFromPaths(sources)).call());
        }
        return classes;
    }

    private static Program load(Path classes, String name) {
        var p = TaiEFrontend.load(classes, name);
        assertNotNull(p.javaExpansion(), "Expected native Java expansion for " + name);
        return p;
    }

    private static String vector(List<Integer> inputs) {
        return inputs.stream().map(Object::toString).collect(Collectors.joining(","));
    }

    private static Analyzer.Result analyze(Program program, Map<Integer, Integer> fixed) {
        return Boolean.getBoolean("deadlock.bench.shared")
                ? Analyzer.analyzeShared(program, Bounds.DEFAULT, fixed, 10_000)
                : Analyzer.analyze(program, Bounds.DEFAULT, fixed, 10_000);
    }

    private static void record(BufferedWriter out, List<String> issues, String name, String family,
                               String query, Analyzer.Status expected, Analyzer.Result r, int states,
                               Runnable verify) throws IOException {
        var w = r.witness();
        String error = "";
        try {
            assertEquals(expected, r.status(), r.reason());
            assertEquals(expected == DEADLOCK, w != null);
            assertTrue(r.graph().javaThreads());
            if (w != null) assertEquals(w.cycle().size(), r.waits().size());
            verify.run();
        } catch (AssertionError | RuntimeException ex) {
            error = ex.toString().replaceAll("[\\t\\r\\n]", " ");
            issues.add(name + " " + query + " " + error);
        }
        out.write(String.join("\t", name, family, query, expected.name(), r.status().name(),
                w == null ? "0" : "" + w.cycle().size(), w == null ? "" : vector(w.inputs()),
                "" + r.javaPaths(), "" + states, "" + r.elapsedNanos() / 1000,
                "" + r.solverNanos() / 1000, "" + error.isEmpty(), error) + "\n");
    }

    private static void checkIssues(List<String> issues) {
        assertTrue(issues.isEmpty(), () -> issues.size() + " failures\n"
                + String.join("\n", issues.stream().limit(12).toList()));
    }

    @Test
    void handwritten() throws IOException {
        checkCatalog("java", ROOT.resolve("java"), ROOT.resolve("java"));
    }

    @Test
    void extractedProtocols() throws IOException {
        var dir = ROOT.resolve("jacontebe");
        checkCatalog("jacontebe", dir, dir.resolve("java"));
    }

    private void checkCatalog(String group, Path manifest, Path sources) throws IOException {
        List<Path> files;
        try (var tree = Files.list(sources)) {
            files = tree.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
        var classes = compile(files);
        var issues = new ArrayList<String>();
        var names = new TreeSet<String>();
        try (var batch = SolverBatch.open();
             var out = Files.newBufferedWriter(output().resolve(group + ".tsv"))) {
            out.write(HEADER);
            for (String file : List.of("cases.tsv", "fixed.tsv")) {
                boolean fixed = file.equals("fixed.tsv");
                if (fixed && !Files.exists(manifest.resolve(file))) continue;
                for (var line : Files.readAllLines(manifest.resolve(file)).stream().skip(1).toList()) {
                    var c = line.split("\t");
                    String name = c[0];
                    if (!fixed) assertTrue(names.add(name), "Duplicate entry " + name);
                    else assertTrue(names.contains(name), "Missing symbolic entry " + name);
                    var program = load(classes, name);
                    var expected = Analyzer.Status.valueOf(c[1]);
                    int size = Integer.parseInt(c[2]);
                    var inputs = c.length < 4 || c[3].equals("-") ? List.<Integer>of()
                            : Arrays.stream(c[3].split(",")).map(Integer::valueOf).toList();
                    var constraints = new HashMap<Integer, Integer>();
                    if (fixed) {
                        assertEquals(program.javaExpansion().inputs().size(), inputs.size(), name);
                        for (int i = 0; i < inputs.size(); i++) constraints.put(i, inputs.get(i));
                    }
                    var result = analyze(program, constraints);
                    record(out, issues, name, group, fixed ? vector(inputs) : "entry", expected, result, 0, () -> {
                        var w = result.witness();
                        assertEquals(size, w == null ? 0 : w.cycle().size());
                        if (w != null && !inputs.isEmpty()) assertEquals(inputs, w.inputs());
                    });
                }
                out.flush();
            }
        }
        assertFalse(names.isEmpty());
        assertEquals(files.stream().map(p -> p.getFileName().toString()).sorted().toList(),
                names.stream().map(s -> s + ".java").sorted().toList(), "Every source needs a label");
        checkIssues(issues);
    }

    @Test
    void generated() throws IOException {
        boolean full = Boolean.getBoolean("deadlock.bench.full");
        int extra = Integer.parseInt(System.getProperty("deadlock.bench.extra", full ? "128" : "0"));
        long seed = Long.decode(System.getProperty("deadlock.bench.seed", "0x5a17"));
        assertTrue(extra >= 0);
        var scenarios = JavaScenario.generate(ROOT.resolve("catalog.tsv"), full, extra, seed);
        assertEquals((full ? 1454 : 83) + extra, scenarios.size());
        var output = output();
        var sourceDir = Files.createDirectories(output.resolve("sources"));
        var sources = new ArrayList<Path>();
        for (var c : scenarios) {
            sources.add(Files.writeString(sourceDir.resolve(c.name() + ".java"), c.source()));
        }
        var classes = compile(sources);
        var issues = new ArrayList<String>();
        try (var batch = SolverBatch.open();
             var out = Files.newBufferedWriter(output.resolve("generated.tsv"))) {
            out.write(HEADER);
            int count = 0;
            for (var c : scenarios) {
                var program = load(classes, c.name());
                boolean possible = false;
                int states = 0;
                for (var p : c.domain().representatives) {
                    var answer = c.oracle(p.x(), p.y()).search();
                    possible |= answer.deadlock();
                    states += answer.states();
                    compare(out, issues, program, c, p, answer.deadlock(), answer.states());
                }
                if (c.domain() == JavaScenario.Domain.NONE) {
                    var answer = c.oracle(0, 0).search();
                    possible = answer.deadlock();
                    states = answer.states();
                }
                compare(out, issues, program, c, null, possible, states);
                if (++count % 25 == 0) out.flush();
            }
        }
        checkIssues(issues);
    }

    private static void compare(BufferedWriter out, List<String> issues, Program program, JavaScenario c,
                                JavaScenario.Point fixed, boolean possible, int states) throws IOException {
        var result = analyze(program, fixed == null ? Map.of() : fixed.fixed());
        String query = fixed == null ? "entry" : fixed.x() + "," + fixed.y();
        record(out, issues, c.name(), c.family(), query, possible ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS,
                result, states, () -> {
                    var w = result.witness();
                    if (fixed != null && w != null) assertEquals(List.of(fixed.x(), fixed.y()), w.inputs());
                    if (fixed == null && w == null && c.domain() != JavaScenario.Domain.NONE) {
                        // Every feasible partition is separately checked with fixed parameters.
                        return;
                    }
                    var point = fixed;
                    if (point == null) {
                        point = c.domain() == JavaScenario.Domain.NONE ? new JavaScenario.Point(0, 0)
                                : new JavaScenario.Point(w.inputs().get(0), w.inputs().get(1));
                    }
                    verify(c, c.oracle(point.x(), point.y()), result, point);
                });
    }

    // Labels are assigned in source allocation order. There is exactly one allocation per
    // lock, before any thread creation. Account separately for monitors and explicit locks.
    private static void verify(JavaScenario c, ScheduleOracle oracle, Analyzer.Result r, JavaScenario.Point point) {
        var g = r.graph();
        var ids = g.events().stream().filter(e -> e.kind() == Event.Kind.REQUIRE)
                .map(e -> Math.abs(e.arg().value())).distinct().sorted().toList();
        var keys = new ArrayList<>(c.locks());
        assertEquals(keys.size(), ids.size(), "Missing or aliased resource");
        var labels = new HashMap<Integer, Integer>();
        for (int i = 0; i < ids.size(); i++) {
            labels.put(c.explicit().contains(keys.get(i)) ? -ids.get(i) : ids.get(i), keys.get(i));
        }
        // The shared pass retains both arms. This corpus has no shared memory:
        // a concrete entry vector determines the full local scripts and the
        // active CREATEs. Number only their descendants in creation order.
        var inputs = List.of(point.x(), point.y());
        var threads = new HashMap<Integer, Integer>();
        threads.put(0, 0);
        var cache = new IdentityHashMap<Expr, Integer>();
        var selected = new ArrayList<Event>();
        for (var e : g.events()) {
            if (!threads.containsKey(e.tid())) continue;
            if (r.shared() != null && e.guard().evaluate(inputs, cache) == 0) continue;
            if (e.kind() == Event.Kind.CREATE) assertNull(threads.put(e.arg().value(), threads.size()));
            selected.add(e);
        }
        if (r.shared() == null) assertEquals(g.threadCount(), threads.size());
        assertEquals(oracle.scripts().size(), threads.size());
        for (int tid : threads.keySet()) {
            var actual = new ArrayList<Action>();
            boolean exited = false;
            for (var e : selected) {
                if (e.tid() != tid) continue;
                assertFalse(exited);
                int id = e.arg().value();
                if (e.kind() == Event.Kind.EXIT) exited = true;
                else actual.add(switch (e.kind()) {
                    case CREATE -> start(threads.get(id));
                    case JOIN -> join(threads.get(id));
                    case REQUIRE -> take(labels.get(id));
                    case RELEASE -> drop(labels.get(id));
                    default -> throw new AssertionError("Unexpected event " + e);
                });
            }
            assertTrue(exited);
            assertEquals(oracle.scripts().get(threads.get(tid)), actual, "Thread " + tid);
        }
        var w = r.witness();
        if (w != null) assertTrue(oracle.accepts(moves(w.prefix(), labels, threads), moves(w.cycle(), labels, threads)),
                "Independent replay rejected this input, schedule or waiting cycle");
    }

    private static List<Move> moves(List<Candidate.Step> steps, Map<Integer, Integer> labels,
                                    Map<Integer, Integer> threads) {
        return steps.stream().map(s -> new Move(threads.get(s.tid()), Kind.valueOf(s.kind().name()), switch (s.kind()) {
            case REQUIRE, RELEASE -> labels.get(s.arg());
            case CREATE, JOIN -> threads.get(s.arg());
            default -> s.arg();
        })).toList();
    }
}
