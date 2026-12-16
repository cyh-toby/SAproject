import deadlock.Analyzer;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.symbolic.EventGraphBuilder;

import javax.tools.ToolProvider;
import java.io.PrintWriter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Independent source-level loop counts for the single-thread, non-reentrant lock model. */
public class LoopBenchmark {
    private static final int[] INPUTS = {0, 1, 2, 3, 4, 5, 6, -1, -2, -3};
    private static final int[] BUDGETS = {4, 0, 1, 2, 3, 5, 6};
    private static final String SAFE = "NO_DEADLOCK_WITHIN_BOUNDS";
    private static final String DEADLOCK = "DEADLOCK";

    // @ marks the exact start of the source-level body in the reference program.
    private static List<String> templates() {
        var tests = List.of("i < x", "i < x && i < 4", "i < x || i < 2",
                "i < x && (i < 2 || i < 5)", "i < x && (i < 2 || i < 5) && i != 4",
                "i < x && (i < 2 || i == 2 || i == 3)", "(i < x || i == 5) && i < 4",
                "(i < x && i < 3) || (i < 6 && i < x - 1)", "cond(i,x)", "touchAnd(i) < x",
                "(i < 2 ? i : i+1) < x", "i < x && (i==0 ? 1 : 2) > 0");
        var bodies = List.of("i++;", "i++; touch(i);", "if(i==2) break; i++;",
                "if(i>=2 || x==1) break; i++;", "if(i>=2 || x==1 || x==3) break; i++;",
                "i++; if(i==2) break;", "i++; if(i>=2 || x==1) break;",
                "i++; if(i>=2 && x==1) break;", "i++; if(i==2) continue; touch(i);",
                "i++; if(i==2) return;", "i++; if(i==1) touch(i);",
                "i++; if(i==2) touch(i); else touch(-i);");
        var programs = new ArrayList<String>();
        for (var test : tests) for (var body : bodies) {
            programs.add("while (" + test + ") {\n    @" + body + "\n}");
        }
        for (var test : tests) for (var body : bodies) {
            programs.add("do {\n    @" + body + "\n} while (" + test + ");");
        }
        for (var outer : List.of("while(i<2) { @! }", "do { @! } while (i<2);", "for (; i<2;) { @! }")) {
            for (var inner : List.of("while(j<x) { @j++; }", "do { @j++; } while(j<x);",
                    "for(;j<x;j++) { @touch(j); }", "while(j<x) { @if (j==1) break; j++; }",
                    "while(j<x) { @j++; if (j==1) continue; }")) {
                for (var body : List.of(inner + " i++;", "i++; " + inner, "i++; j=0; " + inner, inner + " i++; j=0;")) {
                    programs.add(outer.replace("!", body));
                }
            }
        }
        for (var test : List.of("i>=x", "i==x || i>=6", "i>=6 || i==x", "i>=id(x)", "i>=x && i>0")) {
            for (var loop : List.of("while (true)", "for(;;)")) {
                programs.add(loop + " {\n    @if (" + test + ") break;\n    i++;\n}");
                programs.add(loop + " {\n    @i++;\n    if (" + test + ") break;\n}");
            }
        }
        for (var branch : List.of("continue", "break", "return")) {
            programs.add("while (i<x) {\n    @i++;\n    if (i==3) " + branch + ";\n}");
        }
        return programs;
    }

    private static String id(int i) {
        return "p" + String.format(java.util.Locale.ROOT, "%03d", i);
    }

    private static String source(List<String> programs) {
        var src = new StringBuilder("""
                public class Loops {
                    static void self(int k) {Sync.lock_require(k); Sync.lock_require(k);}
                    static void touch(int k) {Sync.lock_require(k); Sync.lock_release(k);}
                    static int id(int x) { return x; }
                    static int touchAnd(int x) { touch(x); return x; }
                    static boolean cond(int i, int n) { return i < n; }
                """);
        for (int i = 0; i < programs.size(); i++) {
            var body = programs.get(i);
            src.append("\n    public static void ").append(id(i)).append("(int x) {\n")
                    .append(body.contains("j") ? "        int i=0,j=0;\n" : "        int i=0;\n")
                    .append("        ").append(body.replace("\n", "\n        ")).append("\n")
                    .append("        self(i);\n    }\n");
        }
        return src.append("}\n").toString();
    }

    private static Path compile(Path directory, String source, boolean reference, boolean marked) throws Exception {
        Files.createDirectories(directory);
        var classes = Files.createDirectories(directory.resolve("classes"));
        var loops = Files.writeString(directory.resolve("Loops.java"),
                source.replace("@", reference ? "Sync.enter(); " : ""));
        var sync = Files.writeString(directory.resolve("Sync.java"), reference ? """
                import java.util.*;
                public class Sync {
                    public static List<String> trace = new ArrayList<>();
                    static void lock_require(int k) { trace.add("R" + k); }
                    static void lock_release(int k) { trace.add("L" + k); }
                    static void enter() {
                        if (trace.size() > 5000) throw new IllegalStateException("Unbounded reference");
                        trace.add("I");
                    }
                }
                """ : """
                public class Sync {
                    static native void lock_require(int k);
                    static native void lock_release(int k);
                }
                """);
        if (marked) {
            // MarkLoops only sees ordinary Java source, without the oracle's @ annotations.
            MarkLoops.compile(classes, List.of(loops, sync));
        } else if (ToolProvider.getSystemJavaCompiler().run(null, null, null, "-proc:none", "-g", "--release", "17",
                "-encoding", "UTF-8", "-d", classes.toString(), loops.toString(), sync.toString()) != 0) {
            throw new IllegalStateException("Failed to compile " + directory);
        }
        return classes;
    }

    // Stop at the first forbidden entry. Keep operations in the condition after the last legal ITER.
    private static List<String> bounded(List<String> concrete, int iterations) {
        var result = new ArrayList<String>();
        for (var event : concrete) {
            if (event.equals("I") && iterations-- == 0) {
                result.add("CUT");
                return result;
            }
            result.add(event);
        }
        result.add("EXIT");
        return result;
    }

    private static List<String> trace(EventGraph graph, int input) {
        var events = new ArrayList<String>();
        var cache = new IdentityHashMap<Expr, Integer>();
        var inputs = List.of(input);
        for (var e : graph.events()) {
            if (e.guard().evaluate(inputs, cache) == 0) continue;
            events.add(switch (e.kind()) {
                case REQUIRE -> "R" + e.arg().evaluate(inputs, cache);
                case RELEASE -> "L" + e.arg().evaluate(inputs, cache);
                case ITER -> "I";
                case EXIT -> "EXIT";
                case CUT -> e.unknown() ? "UNKNOWN " + e.reason() : "CUT";
                default -> throw new AssertionError(e);
            });
        }
        return events;
    }

    private static String classify(List<String> trace) {
        var held = new HashSet<String>();
        for (var event : trace) {
            if (event.startsWith("R") && !held.add(event.substring(1))) return DEADLOCK;
            if (event.startsWith("L") && !held.remove(event.substring(1))) throw new AssertionError(trace);
            if (event.startsWith("UNKNOWN")) return "UNKNOWN";
        }
        return SAFE;
    }

    private static String compare(List<String> expected, List<String> actual) {
        if (expected.equals(actual)) return "exact";
        if (classify(actual).equals("UNKNOWN")) {
            return actual.stream().anyMatch(s -> s.startsWith("UNKNOWN ambiguous "))
                    ? "unknown" : "unexpected_unknown";
        }
        if (classify(expected).equals(classify(actual))) return "trace_only";
        return classify(actual).equals(DEADLOCK) ? "over" : "under";
    }

    private static String verdict(String expected, String actual) {
        if ("UNKNOWN".equals(actual)) return "unknown";
        if (expected.equals(actual)) return "match";
        return DEADLOCK.equals(actual) ? "false_positive" : "false_negative";
    }

    private static void tally(Map<String, Integer> counts, int budget, String key) {
        counts.merge("all." + key, 1, Integer::sum);
        if (budget == 4) counts.merge("default." + key, 1, Integer::sum);
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length == 0 ? "default" : args[0];
        if (!List.of("none", "default", "all").contains(mode)) {
            throw new IllegalArgumentException("Use none, default or all");
        }
        Path out = Path.of(args.length > 1 ? args[1] : "build/bench-frontcheck/current");
        var samples = templates();
        var src = source(samples);
        boolean marked = args.length > 2 && args[2].equals("marked");
        var classes = compile(out.resolve("input"), src, false, marked);
        var oracle = compile(out.resolve("reference"), src, true, false);
        var program = TaiEFrontend.load(classes, "<Loops: void p000(int)>");
        var counts = new TreeMap<String, Integer>();
        try (var loader = new URLClassLoader(new URL[]{oracle.toUri().toURL()}, ClassLoader.getPlatformClassLoader());
             var log = new PrintWriter(Files.newBufferedWriter(out.resolve("results.tsv")))) {
            var methods = loader.loadClass("Loops");
            @SuppressWarnings("unchecked")
            var events = (List<String>) loader.loadClass("Sync").getField("trace").get(null);
            log.println("method\tx\tbudget\tjvm\tfixed\tsymbolic\tfixed_diff\tsymbolic_diff\texpected\tsolver\tverdict");
            for (int i = 0; i < samples.size(); i++) {
                var method = methods.getMethod(id(i), int.class);
                var entry = new Program("<Loops: void " + id(i) + "(int)>", program.methods());
                for (int budget : BUDGETS) {
                    var bounds = new Bounds(4, budget, 3, 16);
                    var graph = new EventGraphBuilder(entry, bounds).build(Map.of());
                    for (int x : INPUTS) {
                        events.clear();
                        method.invoke(null, x);
                        var expected = bounded(events, budget);
                        var fixed = trace(new EventGraphBuilder(entry, bounds).build(Map.of(0, x)), x);
                        var symbolic = trace(graph, x);
                        var fixedDiff = compare(expected, fixed);
                        var symDiff = compare(expected, symbolic);
                        tally(counts, budget, "fixed." + fixedDiff);
                        tally(counts, budget, "symbolic." + symDiff);
                        String status = "-", verdict = "-";
                        if (mode.equals("all") || (budget == 4 && mode.equals("default"))) {
                            status = Analyzer.analyze(entry, bounds, Map.of(0, x), 5000).status().name();
                            verdict = verdict(classify(expected), status);
                            tally(counts, budget, "smt." + verdict);
                            if (!status.equals(classify(fixed))) tally(counts, budget, "smt.trace_mismatch");
                        }
                        log.println(String.join("\t", id(i), String.valueOf(x), String.valueOf(budget),
                                String.join(" ", expected), String.join(" ", fixed), String.join(" ", symbolic),
                                fixedDiff, symDiff, classify(expected), status, verdict));
                    }
                }
                log.flush();
                if ((i + 1) % 50 == 0) System.out.println("Completed " + (i + 1) + " methods");
            }
            if (log.checkError()) throw new IllegalStateException("Unable to write results");
        }
        try (var summary = new PrintWriter(Files.newBufferedWriter(out.resolve("summary.txt")))) {
            summary.printf("methods=%d inputs=%d budgets=%d smt=%s marked=%s%n",
                    samples.size(), INPUTS.length, BUDGETS.length, mode, marked);
            counts.forEach((k, v) -> summary.println(k + "=" + v));
        }
        System.out.print(Files.readString(out.resolve("summary.txt")));
        boolean failed = counts.keySet().stream().anyMatch(name ->
                name.endsWith(".over") || name.endsWith(".under") || name.endsWith(".trace_only")
                        || name.endsWith(".unexpected_unknown") || name.endsWith(".trace_mismatch")
                        || name.contains(".false_") || (marked && name.endsWith(".unknown")));
        if (failed) throw new AssertionError("Loop discrepancies: see " + out.resolve("results.tsv"));
    }
}
