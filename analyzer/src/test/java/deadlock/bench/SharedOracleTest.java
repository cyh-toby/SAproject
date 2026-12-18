package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Event;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static deadlock.Analyzer.Status.*;
import static deadlock.bench.SharedOracle.*;
import static deadlock.bench.SharedProgram.Op.*;
import static org.junit.jupiter.api.Assertions.*;

/** Independent SC interleaving search, including an input-specific check of each witness. */
@Tag("shared-benchmark")
@Isolated("The generated Java sources share a single Tai-e World")
class SharedOracleTest {
    private record Case(SharedProgram program, Answer zero, Answer key) {
        static Case of(SharedProgram program) {
            return new Case(program, new SharedOracle(program, 0).search(), new SharedOracle(program, 73).search());
        }

        Answer symbolic() {
            // All generated programs have at most one possible ring length.
            if (zero.cycle() != 0 && key.cycle() != 0) assertEquals(zero.cycle(), key.cycle());
            return new Answer(Math.max(zero.cycle(), key.cycle()), zero.states() + key.states(),
                    zero.canTerminate() || key.canTerminate());
        }
    }

    private static List<Case> generate(boolean full) {
        var tests = new ArrayList<Case>();
        var covered = new HashSet<String>();
        for (var program : SharedProgram.generate()) {
            var c = Case.of(program);
            // Smoke tests keep both input-dependent and impossible cycles in each
            // family, plus a lossy increment whose two inputs both admit a cycle.
            if (!full) {
                if (c.zero.cycle() != 0 && c.key.cycle() != 0 && !program.family().equals("count")) continue;
                if (!covered.add(program.family() + "/" + c.zero.cycle() + "/" + c.key.cycle())) continue;
            }
            tests.add(c);
        }
        assertEquals(full ? 172 : 18, tests.size());
        return tests;
    }

    @Test
    void replayRejectsInventedValuesAndFutureWrites() {
        var worker = List.of(IF_READY, A, UNLOCK_A, END_IF);
        var sample = new SharedProgram("Probe", "join", List.of(
                List.of(A, START, SIGNAL, JOIN, UNLOCK_A), worker, List.of()));
        var sc = new SharedOracle(sample, 73);
        var acquire = new Move(0, "REQUIRE", 1);
        var start = new Move(0, "CREATE", 1);
        var write = new Move(0, "WRITE", 1, SIGNAL.source);
        var read = new Move(1, "READ", 1, IF_READY.source);
        var waits = List.of(new Move(0, "JOIN", 1), new Move(1, "REQUIRE", 1));
        var prefix = List.of(acquire, start, write, read);
        assertTrue(sc.accepts(prefix, waits));
        assertTrue(sc.accepts(List.of(acquire, start), waits)); // Elided read/write can be completed.
        assertFalse(sc.accepts(List.of(acquire, start, read, write), waits));
        assertFalse(new SharedOracle(sample, 0).accepts(prefix, waits));
        assertFalse(sc.accepts(List.of(acquire, start, write,
                new Move(1, "READ", 0, IF_READY.source)), waits));
        var late = new SharedProgram("TooLate", "join", List.of(
                List.of(A, START, JOIN, SIGNAL, UNLOCK_A), worker, List.of()));
        assertFalse(new SharedOracle(late, 73).accepts(List.of(acquire, start), waits));
    }

    @Test
    void compareWithSequentialConsistency(@TempDir Path dir) throws IOException {
        var tests = generate(Boolean.getBoolean("deadlock.bench.full"));
        var output = Path.of(System.getProperty("deadlock.bench.output", dir.toString()));
        var sources = Files.createDirectories(output.resolve("shared-sources"));
        var classes = Files.createDirectory(dir.resolve("classes"));
        var files = new ArrayList<Path>();
        for (var c : tests) {
            files.add(Files.writeString(sources.resolve(c.program.name() + ".java"), c.program.source()));
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var fm = compiler.getStandardFileManager(null, null, null)) {
            var options = List.of("-proc:none", "-g", "--release", "17", "-encoding", "UTF-8",
                    "-classpath", classes.toString(), "-d", classes.toString());
            assertTrue(compiler.getTask(null, fm, null, options, null, fm.getJavaFileObjectsFromPaths(files)).call());
        }
        var issues = new ArrayList<String>();
        try (var batch = SolverBatch.open();
             var out = Files.newBufferedWriter(output.resolve("shared.tsv"))) {
            out.write("class\tfamily\tquery\texpected\tactual\tcycle\tinputs\tstates\tcan_terminate"
                    + "\tanalysis_us\tsmt_us\tverified\treason\n");
            for (var c : tests) {
                var entry = TaiEFrontend.load(classes, c.program.name());
                compare(out, issues, c.program, entry, null, c.symbolic());
                compare(out, issues, c.program, entry, 0, c.zero);
                compare(out, issues, c.program, entry, 73, c.key);
                out.flush();
            }
        }
        assertTrue(issues.isEmpty(), () -> issues.size() + " discrepancies\n"
                + String.join("\n", issues.stream().limit(12).toList()));
    }

    private static void compare(BufferedWriter out, List<String> issues, SharedProgram p, Program entry,
                                Integer fixed, Answer oracle) throws IOException {
        var expected = oracle.cycle() == 0 ? NO_DEADLOCK_WITHIN_BOUNDS : DEADLOCK;
        String query = fixed == null ? "entry" : fixed.toString();
        var result = Analyzer.analyzeShared(entry, Bounds.DEFAULT, fixed == null ? Map.of() : Map.of(0, fixed), 10_000);
        var w = result.witness();
        String error = "";
        try {
            assertEquals(expected, result.status(), result.reason());
            assertEquals(oracle.cycle() != 0, w != null);
            if (w != null) {
                assertEquals(1, w.inputs().size(), "Shared reads must not become entry inputs");
                int x = w.inputs().get(0);
                if (fixed != null) assertEquals(fixed.intValue(), x);
                var concrete = new SharedOracle(p, x);
                assertEquals(oracle.cycle(), concrete.search().cycle(), "Unrealizable witness input");
                assertEquals(oracle.cycle(), w.cycle().size());
                assertTrue(accepts(p, concrete, w), "No SC execution matches this schedule, data and wait cycle");
            }
        } catch (AssertionError | RuntimeException ex) {
            error = ex.toString().replaceAll("[\\t\\r\\n]", " ");
            issues.add(p.name() + " " + query + " " + error);
        }
        out.write(String.join("\t", p.name(), p.family(), query, expected.name(), result.status().name(),
                w == null ? "0" : "" + w.cycle().size(), w == null ? "" : w.inputs().toString(),
                "" + oracle.states(), "" + oracle.canTerminate(), "" + result.elapsedNanos() / 1000,
                "" + result.solverNanos() / 1000, "" + error.isEmpty(), error) + "\n");
    }

    /**
     * Match thread IDs by birth order and allow both bijections from the analyzer's
     * monitor IDs to the two source objects. This avoids assuming a heap numbering
     * scheme. All generated reads and writes occupy separate physical source lines.
     */
    private static boolean accepts(SharedProgram p, SharedOracle oracle, Candidate w) {
        var children = p.threads().get(0).stream().filter(op -> op == START || op == START_HELPER).iterator();
        var roles = new HashMap<Integer, Integer>();
        roles.put(0, 0);
        for (var step : w.prefix()) {
            if (step.kind() != Event.Kind.CREATE) continue;
            if (!children.hasNext() || step.tid() != 0) return false;
            int role = children.next() == START ? 1 : 2;
            if (roles.putIfAbsent(step.arg(), role) != null) return false;
        }
        var ids = Stream.concat(w.prefix().stream(), w.cycle().stream())
                .filter(s -> s.kind() == Event.Kind.REQUIRE || s.kind() == Event.Kind.RELEASE)
                .map(Candidate.Step::arg).distinct().toList();
        if (ids.isEmpty() || ids.size() > 2) return false;
        var source = p.source().lines().toList();
        for (int a : List.of(1, 2)) {
            var locks = new HashMap<Integer, Integer>();
            locks.put(ids.get(0), a);
            if (ids.size() == 2) locks.put(ids.get(1), 3 - a);
            if (oracle.accepts(moves(w.prefix(), roles, locks, source), moves(w.cycle(), roles, locks, source))) {
                return true;
            }
        }
        return false;
    }

    private static List<Move> moves(List<Candidate.Step> steps, Map<Integer, Integer> roles,
                                    Map<Integer, Integer> locks, List<String> source) {
        return steps.stream().map(step -> {
            int tid = roles.get(step.tid());
            String kind = step.kind().name();
            int arg = step.arg();
            return switch (step.kind()) {
                case EXIT -> new Move(tid, kind, 0);
                case CREATE, JOIN -> new Move(tid, kind, roles.get(arg));
                case REQUIRE, RELEASE -> new Move(tid, kind, locks.get(arg));
                case READ, WRITE -> new Move(tid, kind, arg, source.get(step.site().line() - 1).strip());
                default -> throw new AssertionError(step);
            };
        }).toList();
    }
}
