package deadlock.bench;

import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Program;
import deadlock.smt.SolverBatch;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.Isolated;

import javax.tools.ToolProvider;
import java.io.BufferedWriter;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Differential tests of array smashing and index refinement against actual JVM arrays. */
@Tag("shared-benchmark")
@Isolated("Each benchmark directory defines a separate Tai-e World")
class SharedArrayOracleTest {
    private record Sample(String name, String family, String init, String setup, String view,
                          String index, int goal, List<String> updates) {
        boolean sharedIndex() {
            return index.equals("cursor") || index.contains("[");
        }

        String source() {
            var methods = new StringBuilder();
            var calls = new StringBuilder();
            for (int i = 0; i < updates.size(); i++) {
                methods.append("    public static void update").append(i)
                        .append("(int x) { ").append(updates.get(i)).append("; }\n");
                calls.append("            update").append(i).append("(x);\n");
            }
            return """
                    public class %s {
                        public static final int[] cells = %s;
                        public static final int[] alias = cells;
                        public static final int[] other = {17, 29};
                        public static final int[] route = {1, 0};
                        public static int cursor;
                        public static void setup(int x) { %s }
                        public static int locate(int x) { return %s; }
                    %s    public static void main(int x) throws InterruptedException {
                            if (x != 0 && x != 1) return;
                            setup(x);
                            int[] view = %s;
                            Object lock = new Object();
                            Thread reader = new Thread(() -> {
                                int at = locate(x);
                                if (view[at] == %d) synchronized (lock) {}
                            });
                            synchronized (lock) {
                                reader.start();
                    %s            reader.join();
                            }
                        }
                    }
                    """.formatted(name, init, setup, index, methods, view, goal, calls);
        }
    }

    private static final String PAIR = "{17, 29}";

    private static void pair(List<Sample> out, String family, String init, String setup,
                             String view, String index, int goal1, int goal2, String... updates) {
        for (int goal : new int[]{goal1, goal2}) {
            out.add(new Sample("Array_" + family + "_" + out.size(), family, init,
                    setup, view, index, goal, List.of(updates)));
        }
    }

    private static List<Sample> generate(boolean full) {
        var out = new ArrayList<Sample>();
        pair(out, "init", PAIR, "", "alias", "x", 17, 0);
        pair(out, "init", "new int[2]", "", "cells", "1 - x", 0, 29);
        pair(out, "overwrite", PAIR, "cells[0] = 41; cells[x] = 53;", "cells", "0", 41, 53);
        pair(out, "overwrite", PAIR, "cells[0] = 41; cells[1 - x] = 53;", "cells", "x", 41, 53);
        pair(out, "alias", PAIR, "alias[x] = 41; cells[1 - x] = 53;", "cells", "x", 53, 41);
        pair(out, "alias", PAIR, "cells[x] = 41; alias[0] = 53;", "alias", "x", 41, 53);
        pair(out, "separate", PAIR, "other[x] = 41; alias[1 - x] = 53;", "cells", "x", 41, 17);
        pair(out, "separate", PAIR, "cells[x] = 41; other[1 - x] = 53;", "other", "x", 41, 29);
        pair(out, "store", PAIR, "cursor = x; alias[cursor] = 41; cells[1 - x] = 53;",
                "cells", "x", 41, 53);
        pair(out, "store", PAIR, "route[1] = x; cells[route[1]] = 41; alias[0] = 53;",
                "alias", "x", 41, 53);

        // A snapshot can outlive the value of cursor. In the first case only
        // locate(1), cursor=0, alias[1]=41, view[1] can observe the new 41.
        pair(out, "cursor", PAIR, "cursor = x;", "cells", "cursor", 41, 29, "cursor = 0", "alias[1] = 41");
        pair(out, "cursor", PAIR, "", "alias", "cursor", 29, 41, "cursor = x", "cells[1] = 41");
        pair(out, "cursor", PAIR, "", "alias", "cursor", 29, 41, "cells[1] = 41", "cursor = x");
        pair(out, "route", PAIR, "", "cells", "route[0]", 17, 41, "route[0] = x", "alias[0] = 41");
        pair(out, "route", PAIR, "", "cells", "route[0]", 17, 41, "alias[0] = 41", "route[0] = x");
        pair(out, "self", "{1, 0}", "", "alias", "cells[x]", 0, 1, "alias[0] = x", "cells[1] = 1 - x");

        if (!full) {
            var families = new HashSet<String>();
            out.removeIf(s -> !families.add(s.family));
        }
        assertEquals(full ? 32 : 8, out.size());
        return out;
    }

    private record Trace(int x, int beforeIndex, int beforeCell, int index, int value) {}

    /**
     * Execute the generated methods concretely on a fresh class loader per schedule.
     * Each update is one store. The reader takes at most two loads, first its
     * index and then its cell. The two gaps i <= j enumerate every SC ordering.
     * The parent holds the monitor through join, so the guard being true is
     * necessary and sufficient for a cycle. Never run the blocking main method.
     */
    private static List<Trace> enumerate(Sample s, Path classes) throws Exception {
        var traces = new ArrayList<Trace>();
        var urls = new URL[]{classes.toUri().toURL()};
        for (int x = 0; x < 2; x++) {
            for (int j = 0; j <= s.updates.size(); j++) {
                for (int i = s.sharedIndex() ? 0 : j; i <= j; i++) {
                    try (var loader = new URLClassLoader(urls, ClassLoader.getPlatformClassLoader())) {
                        var type = Class.forName(s.name, true, loader);
                        type.getMethod("setup", int.class).invoke(null, x);
                        int[] view = (int[]) type.getField(s.view).get(null);
                        int at = -1, value = 0;
                        for (int k = 0; k <= s.updates.size(); k++) {
                            if (k == i) at = (int) type.getMethod("locate", int.class).invoke(null, x);
                            if (k == j) value = view[at];
                            if (k < s.updates.size()) type.getMethod("update" + k, int.class).invoke(null, x);
                        }
                        traces.add(new Trace(x, i, j, at, value));
                    }
                }
            }
        }
        return traces;
    }

    @Test
    void compareArraySchedules(@TempDir Path dir) throws Exception {
        var samples = generate(Boolean.getBoolean("deadlock.bench.full"));
        var output = Path.of(System.getProperty("deadlock.bench.output", dir.toString()));
        var sources = Files.createDirectories(output.resolve("array-sources"));
        var classes = Files.createDirectory(dir.resolve("classes"));
        var files = new ArrayList<Path>();
        for (var s : samples) files.add(Files.writeString(sources.resolve(s.name + ".java"), s.source()));
        var compiler = ToolProvider.getSystemJavaCompiler();
        try (var fm = compiler.getStandardFileManager(null, null, null)) {
            var options = List.of("-proc:none", "--release", "17", "-g", "-encoding", "UTF-8",
                    "-classpath", classes.toString(), "-d", classes.toString());
            assertTrue(compiler.getTask(null, fm, null, options, null, fm.getJavaFileObjectsFromPaths(files)).call());
        }
        var errors = new ArrayList<String>();
        try (var batch = SolverBatch.open();
             var out = Files.newBufferedWriter(output.resolve("array.tsv"))) {
            out.write("class\tfamily\tquery\texpected\tactual\tcycle\tinputs\tschedules\trefined_reads"
                    + "\tanalysis_us\tsmt_us\tverified\treason\n");
            for (var s : samples) {
                var traces = enumerate(s, classes);
                var program = TaiEFrontend.load(classes, s.name);
                compare(out, errors, program, s, traces, null);
                compare(out, errors, program, s, traces, 0);
                compare(out, errors, program, s, traces, 1);
            }
        }
        assertTrue(errors.isEmpty(), () -> errors.size() + " discrepancies\n" + String.join("\n", errors));
    }

    private static void compare(BufferedWriter out, List<String> errors, Program program, Sample s,
                                List<Trace> traces, Integer fixed) throws IOException {
        String query = fixed == null ? "entry" : fixed.toString();
        var selected = traces.stream().filter(t -> fixed == null || fixed == t.x).toList();
        var expected = selected.stream().anyMatch(t -> t.value == s.goal) ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS;
        var result = Analyzer.analyzeShared(program, Bounds.DEFAULT, fixed == null ? Map.of() : Map.of(0, fixed), 10_000);
        var w = result.witness();
        String error = "";
        try {
            assertEquals(expected, result.status(), result.reason());
            assertEquals(expected == DEADLOCK, w != null);
            if (w != null) {
                var observed = observe(s, result);
                assertEquals(s.goal, observed.value);
                assertTrue(selected.contains(observed), () -> "No JVM execution matches " + observed);
            }
        } catch (AssertionError | RuntimeException ex) {
            error = ex.toString().replaceAll("[\\t\\r\\n]", " ");
            errors.add(s.name + " " + query + " " + error);
        }
        out.write(String.join("\t", s.name, s.family, query, expected.name(), result.status().name(),
                w == null ? "0" : "" + w.cycle().size(), w == null ? "" : w.inputs().toString(),
                "" + selected.size(), result.shared() == null ? "" : "" + result.shared().refinedReads(),
                "" + result.elapsedNanos() / 1000, "" + result.solverNanos() / 1000, "" + error.isEmpty(), error) + "\n");
    }

    private static Trace observe(Sample s, Analyzer.Result result) {
        var w = result.witness();
        assertEquals(1, w.inputs().size());
        assertEquals(2, w.cycle().size());
        var sync = w.prefix().stream().filter(step -> step.kind() != READ && step.kind() != WRITE).toList();
        assertEquals(List.of(REQUIRE, CREATE), sync.stream().map(Candidate.Step::kind).toList());
        assertTrue(sync.stream().allMatch(step -> step.tid() == 0));
        int child = sync.get(1).arg();
        int lock = sync.get(0).arg();
        assertTrue(w.cycle().stream().anyMatch(e -> e.tid() == 0 && e.kind() == JOIN && e.arg() == child));
        assertTrue(w.cycle().stream().anyMatch(e -> e.tid() == child && e.kind() == REQUIRE && e.arg() == lock));
        int stores = 0, beforeIndex = -1, beforeCell = -1, index = -1;
        Candidate.Step cell = null;
        for (var step : w.prefix().stream().dropWhile(e -> e.kind() != CREATE).toList()) {
            if (step.kind() == WRITE) {
                assertEquals(0, step.tid());
                stores++;
            }
            if (step.kind() != READ) continue;
            assertEquals(child, step.tid());
            if (s.sharedIndex() && beforeIndex == -1) {
                beforeIndex = stores;
                index = step.arg();
            } else {
                assertNull(cell);
                beforeCell = stores;
                cell = step;
            }
        }
        assertEquals(s.updates.size(), stores);
        assertNotNull(cell);
        var address = result.shared().accesses().get(cell.eventId()).location();
        int at = Integer.parseInt(address.substring(address.lastIndexOf('[') + 1, address.length() - 1));
        if (s.sharedIndex()) assertEquals(index, at);
        else beforeIndex = beforeCell;
        return new Trace(w.inputs().get(0), beforeIndex, beforeCell, at, cell.arg());
    }
}
