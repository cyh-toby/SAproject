import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;

import javax.tools.ToolProvider;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static deadlock.Analyzer.Status.*;

/** Only the harmless JVM reference is executed. The analyzed program uses Java monitors and self-join. */
public final class JavaLoopBenchmark {
    private static final int[] INPUTS = {0, 1, 2, 3, 4, 5, 6, -1, -2, -3};

    private static Path compile(Path dir, List<String> templates, boolean reference, boolean marked) throws Exception {
        var classes = Files.createDirectories(dir.resolve("classes"));
        var source = new StringBuilder("public class Loops {\n");
        source.append(reference ? """
                    public static final java.util.List<String> trace = new java.util.ArrayList<>();
                    static void touch(int k) { trace.add("R"); trace.add("L"); }
                    static void enter() {
                        if (trace.size() > 5000) throw new IllegalStateException("Unbounded reference");
                        trace.add("I");
                    }
                """ : """
                    static void touch(int k) { synchronized (Loops.class) {} }
                """);
        source.append("""
                    static int id(int x) { return x; }
                    static int touchAnd(int x) { touch(x); return x; }
                    static boolean cond(int i, int n) { return i < n; }
                """);
        for (int i = 0; i < templates.size(); i++) {
            var body = templates.get(i).replace("@", reference ? "enter(); " : "");
            source.append("    public static void p").append(i).append("(int x) throws InterruptedException {\n")
                    .append("        int i = 0, j = 0;\n        ").append(body.replace("\n", "\n        "))
                    .append(reference ? "\n        trace.add(\"J\");" : "\n        Thread.currentThread().join();")
                    .append("\n    }\n");
        }
        var file = Files.writeString(dir.resolve("Loops.java"), source.append("}\n"));
        if (marked) {
            MarkLoops.compile(classes, List.of(file));
        } else if (ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-g", "--release", "17",
                "-encoding", "UTF-8", "-d", classes.toString(), file.toString()) != 0) {
            throw new IllegalStateException("Could not compile " + file);
        }
        return classes;
    }

    private static String bounded(List<String> trace, int budget) {
        var out = new StringBuilder();
        for (var step : trace) {
            if (step.equals("I") && budget-- == 0) return out.append("C").toString();
            out.append(step);
        }
        return out.append("E").toString();
    }

    private static String trace(EventGraph graph, int x) {
        var inputs = List.of(x);
        var values = new IdentityHashMap<Expr, Integer>();
        var out = new StringBuilder();
        for (var e : graph.events()) {
            if (e.guard().evaluate(inputs, values) == 0) continue;
            out.append(switch (e.kind()) {
                case ITER -> "I";
                case REQUIRE -> "R";
                case RELEASE -> "L";
                case JOIN -> {
                    if (e.arg().value() != 0) throw new AssertionError("Expected self-join");
                    yield "J";
                }
                case EXIT -> "E";
                case CUT -> {
                    if (e.unknown() && !e.reason().startsWith("ambiguous ")) throw new AssertionError(e.reason());
                    yield e.unknown() ? "?" : "C";
                }
                default -> throw new AssertionError(e);
            });
        }
        return out.toString();
    }

    private static String expand(Program entry, Bounds bounds, int x, boolean fixed) {
        var graph = entry.javaExpansion().builder().build(bounds, fixed ? Map.of(0, x) : Map.of(), () -> {});
        return trace(graph.slice().graph(), x);
    }

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Path out = Path.of(args[1]);
        boolean marked = args[2].equals("marked");
        var templates = LoopTemplates.templates();
        var classes = compile(out.resolve("input"), templates, false, marked);
        var oracle = compile(out.resolve("reference"), templates, true, false);
        var totals = new TreeMap<String, Integer>();
        try (var loader = new URLClassLoader(new URL[]{oracle.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
             var rows = Files.newBufferedWriter(out.resolve("results.tsv"))) {
            var reference = loader.loadClass("Loops");
            @SuppressWarnings("unchecked")
            var events = (List<String>) reference.getField("trace").get(null);
            rows.write("method\tx\tbudget\tjvm\tfixed\tsymbolic\texpected\tactual\tcomparison\n");
            for (int i = 0; i < templates.size(); i++) {
                String name = "p" + i;
                var method = reference.getMethod(name, int.class);
                var program = TaiEFrontend.load(classes, "<Loops: void " + name + "(int)>");
                if (program.javaExpansion() == null) throw new AssertionError("Expected Java front end");
                for (int x : INPUTS) {
                    events.clear();
                    method.invoke(null, x);
                    for (int budget = 0; budget <= Bounds.DEFAULT_MAX_ITERATIONS; budget++) {
                        var bounds = new Bounds(4, budget, 3, 16);
                        String expected = bounded(events, budget);
                        var label = expected.contains("J") ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS;
                        String fixed = expand(program, bounds, x, true);
                        String symbolic = expand(program, bounds, x, false);
                        boolean unknown = fixed.contains("?");
                        boolean match = fixed.equals(symbolic) && (expected.equals(fixed) || (unknown && !marked));
                        String actual = "-";
                        if (mode.equals("all") || (mode.equals("default") && budget == Bounds.DEFAULT_MAX_ITERATIONS)) {
                            var result = Analyzer.analyze(program, bounds, Map.of(0, x), 5_000);
                            actual = result.status().name();
                            match &= result.status() == (unknown ? UNKNOWN : label);
                            if (result.status() == DEADLOCK) {
                                match &= result.witness().inputs().equals(List.of(x)) && result.witness().cycle().size() == 1;
                            }
                            totals.merge("smt." + actual, 1, Integer::sum);
                        }
                        String comparison = !match ? "mismatch" : unknown ? "unknown" : "match";
                        totals.merge("trace." + comparison, 1, Integer::sum);
                        rows.write(String.join("\t", name, "" + x, "" + budget, expected, fixed, symbolic,
                                label.name(), actual, comparison) + "\n");
                    }
                }
                if (i % 25 == 0) rows.flush();
            }
        }
        var summary = new StringBuilder("methods=" + templates.size() + " mode=" + mode + " marked=" + marked + "\n");
        totals.forEach((key, n) -> summary.append(key).append('=').append(n).append('\n'));
        Files.writeString(out.resolve("summary.txt"), summary);
        System.out.print(summary);
        if (totals.containsKey("trace.mismatch")) throw new AssertionError("Inspect " + out.resolve("results.tsv"));
    }
}
