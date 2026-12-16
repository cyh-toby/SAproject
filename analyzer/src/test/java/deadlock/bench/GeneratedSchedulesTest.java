package deadlock.bench;

import deadlock.Analyzer;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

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
@Tag("benchmark")
class GeneratedSchedulesTest {
    private record Case(String family, String owner, String name, ScheduleOracle left, ScheduleOracle right) {
        String signature() { return "<generated." + owner + ": void " + name + "(int)>"; }
    }

    private final List<Case> cases = new ArrayList<>();
    private final Set<List<ScheduleOracle>> shapes = new HashSet<>();

    private static List<Action> pair(int a, int b) { return List.of(take(a), take(b), drop(b), drop(a)); }
    private static List<Action> crossed(int a, int b) { return List.of(take(a), take(b), drop(a), drop(b)); }
    private static List<Action> separate(int a, int b) { return List.of(take(a), drop(a), take(b), drop(b)); }
    private static List<Action> single(int lock) { return List.of(take(lock), drop(lock)); }

    @SafeVarargs
    private final void add(String family, List<Action>... rows) {
        var script = new ScheduleOracle(List.of(rows));
        add(family, script, script);
    }

    private void add(String family, ScheduleOracle left, ScheduleOracle right) {
        // Root is always 0, then roles are numbered in creation order. Normalize
        // first-use lock labels jointly across both branches to deduplicate renamings.
        var labels = new HashMap<Integer, Integer>();
        if (!shapes.add(List.of(normalize(left, labels), normalize(right, labels)))) return;
        int index = cases.size();
        cases.add(new Case(family, "Schedules" + index / 256, family + "_" + index, left, right));
    }

    private static ScheduleOracle normalize(ScheduleOracle input, Map<Integer, Integer> labels) {
        return new ScheduleOracle(input.scripts().stream().map(row -> row.stream().map(a -> switch (a.kind()) {
            case REQUIRE, RELEASE -> new Action(a.kind(),
                    labels.computeIfAbsent(a.arg(), ignored -> labels.size() + 1), 0);
            default -> a;
        }).toList()).toList());
    }

    private void generate(boolean full, int extra, long seed) {
        var ab = pair(1, 2);
        var ba = pair(2, 1);
        var both = List.of(start(1), start(2));
        var serial = List.of(start(1), join(1), start(2));
        add("reentry", List.of(take(1), take(1)));
        add("reentry", separate(1, 1));
        add("exitedOwner", List.of(start(1), join(1), take(1)), List.of(take(1)));
        add("siblings", both, ab, ba);
        add("siblings", both, ab, ab);
        add("serialized", serial, ab, ba);
        add("joinWindow", List.of(take(1), start(1), join(1), drop(1)), single(1));
        add("joinWindow", List.of(take(1), start(1), drop(1), join(1)), single(1));
        add("forwarded", List.of(take(1), start(1), start(2, 1), join(2), drop(1)),
                single(1), List.of(join(1)));
        add("nested", List.of(take(1), start(1), join(1), drop(1)), List.of(start(2), join(2)), single(1));
        add("partialRing", List.of(start(1), start(2), start(3), start(4)), ab, pair(2, 3), pair(3, 1), single(4));
        add("guard", new ScheduleOracle(List.of(both, ab, ab)), new ScheduleOracle(List.of(both, ba, ba)));
        add("guard", new ScheduleOracle(List.of(both, ab, ab)), new ScheduleOracle(List.of(both, ab, ba)));
        if (full) {
            var workers = List.of(ab, ba, crossed(1, 2), crossed(2, 1), separate(1, 2), separate(2, 1),
                    single(1), single(2), separate(1, 1), separate(2, 2), List.of(take(1)), List.of(take(2)),
                    List.of(take(1), take(1)), List.of(take(2), take(2)));
            for (var a : workers) {
                for (var b : workers) {
                    add("siblings", both, a, b);
                    add("serialized", serial, a, b);
                }
            }
            // Insert CREATE and JOIN into every ordered pair of gaps, including the same gap.
            for (var parent : List.of(ab, crossed(1, 2), separate(1, 2))) {
                for (int create = 0; create <= parent.size(); create++) {
                    for (int wait = create; wait <= parent.size(); wait++) {
                        var actions = new ArrayList<>(parent);
                        actions.add(wait, join(1));
                        actions.add(create, start(1));
                        for (var child : workers) add("joinWindow", actions, child);
                    }
                }
            }
            for (var child : workers) {
                for (int lock : List.of(1, 2)) {
                    for (var parent : List.of(
                            List.of(take(lock), start(1), join(1), drop(lock)),
                            List.of(start(1), take(lock), join(1), drop(lock)),
                            List.of(take(lock), start(1), drop(lock), join(1)))) {
                        add("nested", parent, List.of(start(2), join(2)), child);
                        add("nested", parent, List.of(start(2)), child);
                        add("nested", parent, List.of(take(3 - lock), start(2), join(2), drop(3 - lock)), child);
                    }
                    for (var parent : List.of(
                            List.of(take(lock), start(1), start(2, 1), join(2), drop(lock)),
                            List.of(start(1), start(2, 1), take(lock), join(2), drop(lock)),
                            List.of(take(lock), start(1), start(2, 1), drop(lock), join(2)))) {
                        add("forwarded", parent, child, List.of(join(1)));
                        add("forwarded", parent, child, List.of(take(3 - lock), join(1), drop(3 - lock)));
                    }
                }
            }
            rings(3);
            rings(4);
            // Both threads observe the same sign of x. Combining mismatched arms is unsound.
            for (var a : workers.subList(0, 6)) {
                for (var b : workers.subList(0, 6)) {
                    add("guard", new ScheduleOracle(List.of(both, ab, a)), new ScheduleOracle(List.of(both, ba, b)));
                }
            }
        }
        var random = new SplittableRandom(seed);
        int goal = Math.addExact(cases.size(), extra);
        int collisions = 0;
        while (cases.size() < goal) {
            int previous = cases.size();
            add("random", List.of(start(1), start(2), start(3), join(1)),
                    randomRow(random), randomRow(random), randomRow(random));
            if (previous == cases.size() && ++collisions > Math.max(1000, extra * 10L)) {
                throw new IllegalArgumentException("Cannot generate " + extra + " distinct random protocols");
            }
        }
    }

    private void rings(int n) {
        int combinations = n == 3 ? 27 : 81;
        for (int mask = 0; mask < combinations; mask++) {
            var rows = new ArrayList<List<Action>>();
            rows.add(List.of(start(1), start(2), start(3), start(4)));
            int digits = mask;
            for (int a = 1; a <= n; a++, digits /= 3) {
                int b = a % n + 1;
                rows.add(switch (digits % 3) {
                    case 0 -> pair(a, b);
                    case 1 -> pair(b, a);
                    default -> separate(a, b);
                });
            }
            if (n == 3) rows.add(single(4)); // An unrelated runnable worker may coexist with the cycle.
            var script = new ScheduleOracle(rows);
            add(n == 3 ? "partialRing" : "ring", script, script);
        }
    }

    private static List<Action> randomRow(SplittableRandom random) {
        var held = new ArrayList<Integer>();
        var row = new ArrayList<Action>();
        for (int i = 0; i < 3; i++) {
            int lock;
            do { lock = random.nextInt(1, 5); } while (held.contains(lock));
            row.add(take(lock));
            held.add(lock);
            if (random.nextBoolean()) row.add(drop(held.remove(random.nextInt(held.size()))));
        }
        while (!held.isEmpty()) row.add(drop(held.remove(random.nextInt(held.size()))));
        return row;
    }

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
            if (!c.owner.equals(owner)) {
                if (owner != null) out.append("}\n");
                owner = c.owner;
                out.append("class ").append(owner).append(" {\n");
            }
            for (int t = 0; t < c.left.scripts().size(); t++) {
                var left = c.left.scripts().get(t);
                var right = c.right.scripts().get(t);
                out.append("    static void ").append(c.name).append(t == 0 ? "" : "_t" + t).append("(int x) {\n");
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
                    yield "int t" + arg + " = Sync.thread_create(" + c.owner + "::" + c.name + "_t" + arg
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
            var chosen = x <= 0 ? c.left : c.right;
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
        generate(full, extra, seed);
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
                var left = c.left.search();
                boolean guarded = c.left != c.right;
                var right = guarded ? c.right.search() : left;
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
                rows.write(String.join("\t", c.signature(), c.family, status(possible).name(), result.status().name(),
                        "" + examined, "" + c.left.scripts().size(),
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
