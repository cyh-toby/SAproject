package deadlock.bench;

import deadlock.Analyzer;
import deadlock.bench.ScheduleCorpus.Case;
import deadlock.frontend.taie.TaiEFrontend;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Program;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static deadlock.Analyzer.Status.DEADLOCK;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static deadlock.bench.ScheduleOracle.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Compile a deterministic corpus in one javac invocation and analyze all entries
 * in a single Tai-e World. Set deadlock.bench.full=true for the full matrix,
 * deadlock.bench.output for a retained source and TSV, and deadlock.bench.extra
 * and deadlock.bench.seed to change the random suffix. Equivalent environment
 * variables use the DEADLOCK_BENCH_ prefix.
 */
@Tag("legacy-benchmark")
class GeneratedSchedulesTest {
    private List<Case> cases;

    /** The two traces correspond to x <= 0 and x > 0, respectively. */
    private String source() {
        var out = new StringBuilder("""
                package generated;
                class Sync {
                    interface Target { void run(int x); }
                    static native void lock_require(int lock);
                    static native void lock_release(int lock);
                    static native int thread_create(Target entry, int x);
                    static native void thread_join(int tid);
                }
                """);
        String owner = null;
        for (Case c : cases) {
            if (!c.owner().equals(owner)) {
                if (owner != null) out.append("}\n");
                owner = c.owner();
                out.append("class ").append(owner).append(" {\n");
            }
            for (int t = 0; t < c.left().scripts().size(); t++) {
                var left = c.left().scripts().get(t);
                var right = c.right().scripts().get(t);
                out.append("    static void ").append(c.name()).append(t == 0 ? "" : "_t" + t).append("(int x) {\n");
                if (left.equals(right)) {
                    write(out, c, left, "        ");
                } else {
                    out.append("        if (x <= 0) {\n");
                    write(out, c, left, "            ");
                    out.append("        } else {\n");
                    write(out, c, right, "            ");
                    out.append("        }\n");
                }
                out.append("    }\n");
            }
        }
        return out.append("}\n").toString();
    }

    private static void write(StringBuilder out, Case c, List<Action> row, String indent) {
        var local = new HashSet<Integer>();
        for (var op : row) {
            int arg = op.arg();
            String line = switch (op.kind()) {
                case REQUIRE -> "Sync.lock_require(" + arg + ");";
                case RELEASE -> "Sync.lock_release(" + arg + ");";
                case CREATE -> {
                    local.add(arg);
                    String pass = op.passedHandle() == 0 ? "x" : "t" + op.passedHandle();
                    yield "int t" + arg + " = Sync.thread_create(" + c.owner() + "::" + c.name() + "_t" + arg
                            + ", " + pass + ");";
                }
                case JOIN -> "Sync.thread_join(" + (local.contains(arg) ? "t" + arg : "x") + ");";
                case EXIT -> throw new AssertionError("EXIT is implicit");
            };
            out.append(indent).append(line).append('\n');
        }
    }

    private static String config(String key, String fallback) {
        return System.getProperty("deadlock.bench." + key,
                System.getenv().getOrDefault("DEADLOCK_BENCH_" + key.toUpperCase(java.util.Locale.ROOT), fallback));
    }

    private static List<Move> moves(List<Candidate.Step> steps) {
        return steps.stream().map(s -> new Move(s.tid(), Kind.valueOf(s.kind().name()), s.arg())).toList();
    }

    private static Analyzer.Status status(boolean possible) {
        return possible ? DEADLOCK : NO_DEADLOCK_WITHIN_BOUNDS;
    }

    private static Analyzer.Result compare(Program program, Case c, boolean possible,
                                           Integer fixed, List<String> issues) {
        var result = Analyzer.analyze(program, Bounds.DEFAULT, fixed == null ? Map.of() : Map.of(0, fixed), 10_000);
        String label = fixed == null ? "symbolic" : "x=" + fixed;
        if (result.status() != status(possible)) {
            issues.add(label + " expected " + status(possible) + ", got " + result.status() + " " + result.reason());
        } else if ((result.witness() != null) != possible) {
            issues.add(label + " inconsistent witness presence");
        } else if (possible) {
            var witness = result.witness();
            int x = witness.inputs().get(0);
            var chosen = x <= 0 ? c.left() : c.right();
            if (fixed != null && fixed != x) issues.add(label + " reported x=" + x);
            if (!chosen.accepts(moves(witness.prefix()), moves(witness.cycle()))) {
                issues.add(label + " rejected by independent schedule replay");
            }
        }
        return result;
    }

    @Test
    void compareGeneratedSchedules(@TempDir Path dir) throws IOException {
        boolean full = Boolean.parseBoolean(config("full", "false"));
        int extra = Integer.parseInt(config("extra", full ? "128" : "0"));
        assertTrue(extra >= 0, "Random case count must be nonnegative");
        long seed = Long.decode(config("seed", "0x5a17"));
        cases = ScheduleCorpus.generateCases(full, extra, seed);
        assertEquals((full ? 1186 : 13) + extra, cases.size(), "Unexpected number of distinct protocols");
        Path output = Files.createDirectories(Path.of(config("output", dir.toString())));
        Path input = Files.writeString(output.resolve("Schedules.java"), source());
        Path classes = Files.createDirectory(dir.resolve("classes"));
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                "-proc:none", "-g", "--release", "17", "-encoding", "UTF-8", "-d", classes.toString(), input.toString()));
        var methods = TaiEFrontend.load(classes, cases.get(0).signature()).methods();
        var mismatches = new ArrayList<String>();
        try (var rows = Files.newBufferedWriter(output.resolve("schedules.tsv"))) {
            rows.write("entry\tfamily\texpected\tactual\tstates\tthreads\tevents\tsolver_us\tanalysis_us"
                    + "\tinput\tcycle_size\tverified\treason\tle0_expected\tle0_actual\tgt0_expected\tgt0_actual\n");
            for (var c : cases) {
                var left = c.left().search();
                boolean guarded = c.left() != c.right();
                var right = guarded ? c.right().search() : left;
                boolean possible = left.deadlock() || right.deadlock();
                var program = new Program(c.signature(), methods);
                var issues = new ArrayList<String>();
                var result = compare(program, c, possible, null, issues);
                String partitions = "\t\t\t";
                if (guarded) {
                    // The only branch test in these methods is x <= 0. A symbolic
                    // positive alone could hide a spurious cycle in the other arm.
                    var zero = compare(program, c, left.deadlock(), 0, issues);
                    var one = compare(program, c, right.deadlock(), 1, issues);
                    partitions = String.join("\t", status(left.deadlock()).name(), zero.status().name(),
                            status(right.deadlock()).name(), one.status().name());
                }
                var witness = result.witness();
                int examined = left.states() + (guarded ? right.states() : 0);
                var reason = String.join("; ", issues).replaceAll("[\\t\\r\\n]", " ");
                rows.write(String.join("\t", c.signature(), c.family(), status(possible).name(), result.status().name(),
                        "" + examined, "" + c.left().scripts().size(),
                        result.graph() == null ? "" : "" + result.graph().events().size(),
                        "" + result.solverNanos() / 1000, "" + result.elapsedNanos() / 1000,
                        witness == null ? "" : witness.inputs().get(0).toString(),
                        witness == null ? "" : "" + witness.cycle().size(), "" + issues.isEmpty(),
                        reason, partitions) + "\n");
                if (!issues.isEmpty()) mismatches.add(c.signature() + " " + reason);
            }
        }
        System.out.printf("Generated schedules: %d, seed=%d, extra=%d, failed=%d%n",
                cases.size(), seed, extra, mismatches.size());
        assertTrue(mismatches.isEmpty(), () -> String.join("\n", mismatches));
    }
}
