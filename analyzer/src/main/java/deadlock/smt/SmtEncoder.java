package deadlock.smt;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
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

    /** A candidate needs replay. Two nulls mean that both the cycle and coverage queries were UNSAT. */
    public record Result(Candidate candidate, String unknownReason) {}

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
