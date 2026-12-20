package deadlock.smt;

import deadlock.model.Bounds;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.ThreadPaths;
import org.sosy_lab.common.ShutdownNotifier;
import org.sosy_lab.java_smt.api.BooleanFormulaManager;
import org.sosy_lab.java_smt.api.ProverEnvironment;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Collect local alternatives in temporary solver scopes. Only solveJava
 * may exclude a region permanently, after checking its schedule. */
final class LocalPathSearch {
    private final Program.LocalTraceBuilder builder;
    private final Bounds bounds;
    private final Map<Integer, Integer> fixed;
    private final JavaInts ints;
    private final ProverEnvironment prover;
    private final BooleanFormulaManager bool;
    private final ShutdownNotifier shutdown;
    private ThreadPaths paths = new ThreadPaths();
    private int seeds;
    private long expansion;

    LocalPathSearch(Program.LocalTraceBuilder builder, Bounds bounds, Map<Integer, Integer> fixed,
                    JavaInts ints, ProverEnvironment prover, BooleanFormulaManager bool, ShutdownNotifier shutdown) {
        this.builder = builder;
        this.bounds = bounds;
        this.fixed = fixed;
        this.ints = ints;
        this.prover = prover;
        this.bool = bool;
        this.shutdown = shutdown;
    }

    int seeds() { return seeds; }
    long expansionNanos() { return expansion; }

    private Program.JavaPath expand(List<Integer> seed) {
        long start = System.nanoTime();
        var path = builder.build(bounds, fixed, seed, paths);
        expansion += System.nanoTime() - start;
        if (path != null) seeds++;
        return path;
    }

    Program.JavaPath next(List<Integer> seed, int limit) throws Exception {
        var path = expand(seed);
        if (path == null) {
            // Incompatible with a previous batch. Rebuild without any cache hits.
            paths = new ThreadPaths();
            path = expand(seed);
        }
        // Check the first seed immediately to keep cheap witnesses cheap.
        if (paths.samples() < 2) return path;
        ints.useBooleanGuards();
        int stop = Math.min(limit, seeds + paths.samples());
        var varying = new ArrayList<Integer>();
        for (int i = 0; i < paths.threadCount(); i++) {
            if (paths.covered(i) != Expr.ONE) varying.add(i);
        }
        if (!varying.isEmpty() && seeds < stop) {
            prover.push(ints.guard(paths.launch()));
            // Prefer a seed that covers a new path in every varying thread.
            // When inputs are correlated, search for one missing row at a time.
            if (varying.size() > 1 && collect(varying, stop)) {
                for (int tid : varying) {
                    if (seeds >= stop || !collect(List.of(tid), stop)) break;
                }
            } else if (varying.size() == 1) {
                collect(varying, stop);
            }
            prover.pop();
        }
        long start = System.nanoTime();
        var merged = paths.merged();
        expansion += System.nanoTime() - start;
        return merged;
    }

    private boolean collect(List<Integer> targets, int stop) throws Exception {
        prover.push();
        try {
            for (int tid : targets) prover.addConstraint(bool.not(ints.guard(paths.covered(tid))));
            while (seeds < stop) {
                shutdown.shutdownIfNecessary();
                if (prover.isUnsat()) return true;
                List<Integer> seed;
                try (var model = prover.getModel()) {
                    seed = ints.decode(model);
                }
                // No permanent blocker for a failed probe. The normal outer
                // search can still visit that input with full memory validation.
                if (expand(seed) == null) return false;
                for (int tid : targets) prover.addConstraint(bool.not(ints.guard(paths.latest(tid))));
            }
            return false;
        } finally {
            prover.pop();
        }
    }
}
