package deadlock.smt;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.SharedGraph;
import org.sosy_lab.common.ShutdownManager;
import org.sosy_lab.common.ShutdownNotifier;
import org.sosy_lab.common.configuration.Configuration;
import org.sosy_lab.common.log.LogManager;
import org.sosy_lab.java_smt.SolverContextFactory;
import org.sosy_lab.java_smt.api.FormulaManager;
import org.sosy_lab.java_smt.api.ProverEnvironment;
import org.sosy_lab.java_smt.api.SolverContext.ProverOptions;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Entry points for bounded-prefix search and optional pruning of impossible creation sites. */
public final class SmtEncoder {
    private SmtEncoder() {}

    private static final int MAX_JAVA_PATHS = 1024;

    /** A candidate needs replay. Two nulls mean that both the cycle and coverage queries were UNSAT. */
    public record Result(Candidate candidate, String unknownReason) {}

    /** Graph for the witness, a reachable gap, or one representative negative path. */
    public record JavaResult(Result result, EventGraph graph, int paths, long expansionNanos,
                             boolean beforeWrites) {}

    public record SharedResult(Result result, SharedGraph compiled, int candidates,
                               int refinedReads, long expansionNanos) {}

    /** One guarded formula for every thread, with incremental cycle, array and gap checks. */
    public static SharedResult solveShared(Program.JavaExpansion program, Bounds bounds,
                                           long timeoutMillis, Map<Integer, Integer> fixed) throws Exception {
        if (program == null || program.sharedBuilder() == null) {
            throw new IllegalArgumentException("Shared analysis requires a native Java entry");
        }
        return withSolver(timeoutMillis, (formulas, prover, shutdown) -> {
            var ints = new JavaInts(formulas, prover, shutdown, program.inputs(), fixed);
            // For unconstrained Java entries the only restrictions are typed
            // fixed arguments, already checked by JavaInts. Avoid a seed query.
            var domain = program.domainFor(fixed);
            if (domain != Expr.ONE) {
                prover.addConstraint(ints.guard(domain));
                if (prover.isUnsat()) throw new IllegalArgumentException("No valid input satisfies the entry domain");
            }
            long start = System.nanoTime();
            var check = new ExpansionChecks(ints, program.inputs().size(), prover, shutdown);
            var compiled = program.sharedBuilder().build(bounds, fixed, check).slice();
            long expansion = System.nanoTime() - start - check.solverNanos;
            ints.reserveReads(compiled);
            var memory = new SharedMemory(compiled, formulas, prover, ints, shutdown);
            var encoding = new PrefixEncoding(formulas, prover, shutdown, ints, compiled.graph(), memory);
            var result = encoding.solve(bounds);
            if (result.candidate() != null) {
                var decoded = result.candidate();
                // Internal memory symbols are derived from the chosen interleaving.
                // They are never user inputs and are deliberately absent during replay.
                result = new Result(new Candidate(decoded.inputs().subList(0, program.inputs().size()),
                        decoded.prefix(), decoded.cycle()), null);
            }
            return new SharedResult(result, compiled, memory.candidates, memory.refinedReads, expansion);
        });
    }

    /**
     * Use one incremental context for input discovery and scheduling. A seed
     * selects branches but is never asserted as the only possible input.
     * Only partitions checked in full are excluded from subsequent queries.
     */
    public static JavaResult solveJava(Program.JavaExpansion program, Bounds bounds,
                                       long timeoutMillis, Map<Integer, Integer> fixed) throws Exception {
        return withSolver(timeoutMillis, (formulas, prover, shutdown) -> {
            var ints = new JavaInts(formulas, prover, shutdown, program.inputs(), fixed);
            var bool = formulas.getBooleanFormulaManager();
            prover.addConstraint(ints.guard(program.domainFor(fixed)));
            int paths = 0;
            long expansion = 0;
            String gap = null;
            EventGraph representative = null;
            while (!prover.isUnsat()) {
                shutdown.shutdownIfNecessary();
                if (paths >= MAX_JAVA_PATHS) {
                    gap = "Symbolic Java path limit " + MAX_JAVA_PATHS + " reached with inputs remaining";
                    break;
                }
                List<Integer> seed;
                try (var model = prover.getModel()) {
                    seed = ints.decode(model);
                }
                long start = System.nanoTime();
                var path = program.builder().build(bounds, fixed, seed);
                expansion += System.nanoTime() - start;
                paths++;
                var condition = ints.guard(path.guard());
                prover.push(condition);
                var encoding = new PrefixEncoding(formulas, prover, shutdown, ints, path.graph());
                var result = encoding.solve(bounds);
                if (result.candidate() != null) {
                    return new JavaResult(result, path.graph(), paths, expansion, false);
                }
                prover.pop();
                if (result.unknownReason() != null && path.beforeWrites() != null) {
                    // The conflicting store might itself be behind a blocked lock.
                    // Keep the original gap unless the restricted prefix has a cycle.
                    prover.push(condition);
                    var prefix = new PrefixEncoding(formulas, prover, shutdown, ints, path.beforeWrites());
                    var early = prefix.solve(bounds);
                    if (early.candidate() != null) {
                        return new JavaResult(early, path.beforeWrites(), paths, expansion, true);
                    }
                    prover.pop();
                }
                // A gap on one input cannot hide a real cycle on a different input.
                if (gap == null) {
                    gap = result.unknownReason();
                    representative = path.graph();
                }
                if (path.guard() == Expr.ONE) break;
                prover.addConstraint(bool.not(condition));
                ints.clearExpressionCache();
            }
            if (paths == 0) gap = "No valid entry inputs satisfy the requested domain and fixed arguments";
            return new JavaResult(new Result(null, gap), representative, paths, expansion, false);
        });
    }

    public static Result solve(EventGraph graph, Bounds bounds, long timeoutMillis) throws Exception {
        return solve(graph, bounds, timeoutMillis, Map.of());
    }

    public static Result solve(EventGraph graph, Bounds bounds, long timeoutMillis,
                               Map<Integer, Integer> fixedInputs) throws Exception {
        return withSolver(timeoutMillis, (formulas, prover, shutdown) -> {
            var ints = new JavaInts(formulas, prover, shutdown, graph.inputs(), fixedInputs);
            var encoding = new PrefixEncoding(formulas, prover, shutdown, ints, graph);
            return encoding.solve(bounds);
        });
    }

    public static boolean feasible(List<EventGraph.Input> inputs, Expr guard, long timeoutMillis)
            throws Exception {
        return withSolver(timeoutMillis, (formulas, prover, shutdown) -> {
            var ints = new JavaInts(formulas, prover, shutdown, inputs, Map.of());
            prover.addConstraint(ints.guard(guard));
            shutdown.shutdownIfNecessary();
            return !prover.isUnsat();
        });
    }

    private interface Query<T> {
        T run(FormulaManager formulas, ProverEnvironment prover, ShutdownNotifier shutdown) throws Exception;
    }

    private static <T> T withSolver(long timeoutMillis, Query<T> query) throws Exception {
        if (timeoutMillis < 0) throw new IllegalArgumentException("Negative solver timeout");
        var shutdown = ShutdownManager.create();
        var notifier = shutdown.getNotifier();
        try (var context = SolverContextFactory.createSolverContext(Configuration.defaultConfiguration(),
                LogManager.createNullLogManager(), notifier, SolverContextFactory.Solvers.Z3);
             var prover = context.newProverEnvironment(ProverOptions.GENERATE_MODELS)) {
            var formulas = context.getFormulaManager();
            if (timeoutMillis == 0) return query.run(formulas, prover, notifier);

            // JavaSMT registers native Z3 context and solver interrupt listeners. One deadline
            // covers encoding, both queries, and decoding. Finish the callback before closing Z3.
            var timer = Executors.newSingleThreadScheduledExecutor();
            try {
                timer.schedule(() -> shutdown.requestShutdown("SMT timeout after " + timeoutMillis + " ms"),
                        timeoutMillis, TimeUnit.MILLISECONDS);
                var result = query.run(formulas, prover, notifier);
                notifier.shutdownIfNecessary();
                return result;
            } catch (Exception e) {
                notifier.shutdownIfNecessary();
                throw e;
            } finally {
                timer.shutdownNow();
                timer.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
            }
        }
    }
}
