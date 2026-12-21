package deadlock.smt;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.SharedGraph;
import org.sosy_lab.common.ShutdownManager;
import org.sosy_lab.common.ShutdownNotifier;
import org.sosy_lab.java_smt.api.FormulaManager;
import org.sosy_lab.java_smt.api.ProverEnvironment;
import org.sosy_lab.java_smt.api.SolverContext.ProverOptions;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Entry points for bounded-prefix search and optional pruning of impossible creation sites. */
public final class SmtEncoder {
    private SmtEncoder() {}

    /** An incomplete pure waiting loop calls for a deeper graph, never a negative verdict. */
    public record Result(Candidate candidate, String unknownReason, boolean deepenWaits) {
        public Result(Candidate candidate, String unknownReason) {
            this(candidate, unknownReason, false);
        }
    }

    public record JavaResult(Result result, SharedGraph compiled, int candidates,
                               int refinedReads, long expansionNanos, int waitDepth) {}

    /** One guarded formula for every thread, with incremental cycle, array and gap checks. */
    public static JavaResult solveJava(Program.JavaExpansion program, Bounds bounds,
                                           long timeoutMillis, Map<Integer, Integer> fixed) throws Exception {
        if (program == null || program.builder() == null) {
            throw new IllegalArgumentException("Expected a native Java entry");
        }
        return withSolver(timeoutMillis, true, (formulas, prover, shutdown) -> {
            var ints = new JavaInts(formulas, prover, shutdown, program.inputs(), fixed);
            // For unconstrained Java entries the only restrictions are typed
            // fixed arguments, already checked by JavaInts. Skip the initial query.
            var domain = program.domainFor(fixed);
            if (domain != Expr.ONE) {
                prover.addConstraint(ints.guard(domain));
                if (prover.isUnsat()) throw new IllegalArgumentException("No valid input satisfies the entry domain");
            }
            var check = new ExpansionChecks(ints, program.inputs().size(), prover, shutdown);
            long expansion = 0;
            boolean probe = bounds.maxIterations() > 1;
            while (true) {
                shutdown.shutdownIfNecessary();
                long start = System.nanoTime();
                var compiled = program.builder().build(bounds, fixed, check).slice();
                expansion += System.nanoTime() - start;
                // Nested monitor protocols can block on the very first pass.
                // Cap each thread's local expansion only. The original total
                // ITER constraint and every live thread still matter. A CUT
                // never counts as a blocked frontier and a miss proves nothing.
                if (probe && compiled.graph().events().size() >= 96 &&
                        compiled.graph().events().stream().anyMatch(e -> e.kind() == Event.Kind.WAIT)
                        && compiled.graph().events().stream().anyMatch(e -> e.kind() == Event.Kind.ITER)) {
                    probe = false;
                    var shallow = new Bounds(bounds.maxCallDepth(), 1, bounds.maxThreadDepth(), bounds.maxThreads());
                    start = System.nanoTime();
                    var first = program.builder().build(shallow, fixed, check).slice();
                    expansion += System.nanoTime() - start;
                    if (first.graph().events().size() < compiled.graph().events().size()) {
                        prover.push();
                        ints.reserveReads(first);
                        var memory = new SharedMemory(first, formulas, prover, ints, shutdown);
                        var hit = new PrefixEncoding(formulas, prover, shutdown, ints, first.graph(), memory)
                                .solve(bounds, true);
                        if (hit.candidate() != null) {
                            return javaResult(program, hit, first, memory, expansion, check);
                        }
                        prover.pop();
                        ints.dropReads(program.inputs().size());
                    }
                }
                boolean canRetry = compiled.graph().events().stream().anyMatch(e ->
                        e.kind() == Event.Kind.CUT && Event.WAIT_DEPTH.equals(e.reason()));
                // Keep input/domain constraints and one deadline. Event numbers,
                // read slots and guards are private to each depth.
                if (canRetry) prover.push();
                ints.reserveReads(compiled);
                var memory = new SharedMemory(compiled, formulas, prover, ints, shutdown);
                var result = schedule(formulas, prover, shutdown, ints, compiled.graph(), memory, bounds);
                if (result.deepenWaits()) {
                    prover.pop();
                    ints.dropReads(program.inputs().size());
                    check.deepenWaits();
                    continue;
                }
                return javaResult(program, result, compiled, memory, expansion, check);
            }
        });
    }

    private static JavaResult javaResult(Program.JavaExpansion program, Result result,
            SharedGraph graph, SharedMemory memory, long expansion, ExpansionChecks check) {
        var decoded = result.candidate();
        if (decoded != null) {
            // Internal memory symbols are derived from the chosen interleaving.
            result = new Result(new Candidate(decoded.inputs().subList(0, program.inputs().size()),
                    decoded.prefix(), decoded.cycle(), decoded.blocked(), decoded.wakeups()), null);
        }
        return new JavaResult(result, graph, memory.candidates, memory.refinedReads,
                expansion - check.solverNanos, check.waitDepth());
    }

    /**
     * A long unrolling can repeat the same lock protocol dozens of times.
     * Search a small prefix first. A witness needs only events in that prefix,
     * but a negative answer (including a gap) always needs the full graph.
     */
    private static Result schedule(FormulaManager formulas, ProverEnvironment prover,
            ShutdownNotifier shutdown, JavaInts ints, EventGraph graph, SharedMemory memory,
            Bounds bounds) throws Exception {
        if (graph.javaThreads() && graph.events().size() >= 64
                && (memory == null || memory.synchronizationOnly()
                && graph.events().stream().noneMatch(e -> e.kind() == Event.Kind.WAIT || e.kind().signals()))) {
            var prefix = firstAcquisitions(graph);
            if (prefix != null) {
                prover.push();
                var early = new PrefixEncoding(formulas, prover, shutdown, ints, prefix, memory).solve(bounds);
                if (early.candidate() != null) return early;
                prover.pop();
            }
        }
        return new PrefixEncoding(formulas, prover, shutdown, ints, graph, memory).solve(bounds);
    }

    private static EventGraph firstAcquisitions(EventGraph graph) {
        int[] count = new int[graph.threadCount()];
        var kept = new ArrayList<Event>();
        for (var e : graph.events()) {
            if (e.guard() != Expr.ONE) return null;
            if (count[e.tid()] == 2) continue;
            kept.add(e); // retain original ids so replay checks the full graph
            if (e.kind() == Event.Kind.REQUIRE) count[e.tid()]++;
        }
        if (kept.size() * 2 > graph.events().size()) return null;
        return new EventGraph(graph.inputs(), kept, graph.threadCount(), graph.threads(), true);
    }

    public static Result solve(EventGraph graph, Bounds bounds, long timeoutMillis) throws Exception {
        return solve(graph, bounds, timeoutMillis, Map.of());
    }

    public static Result solve(EventGraph graph, Bounds bounds, long timeoutMillis,
                               Map<Integer, Integer> fixedInputs) throws Exception {
        return withSolver(timeoutMillis, false, (formulas, prover, shutdown) -> {
            var ints = new JavaInts(formulas, prover, shutdown, graph.inputs(), fixedInputs);
            var encoding = new PrefixEncoding(formulas, prover, shutdown, ints, graph);
            return encoding.solve(bounds);
        });
    }

    public static boolean feasible(List<EventGraph.Input> inputs, Expr guard, long timeoutMillis)
            throws Exception {
        return withSolver(timeoutMillis, false, (formulas, prover, shutdown) -> {
            var ints = new JavaInts(formulas, prover, shutdown, inputs, Map.of());
            prover.addConstraint(ints.guard(guard));
            shutdown.shutdownIfNecessary();
            return !prover.isUnsat();
        });
    }

    private interface Query<T> {
        T run(FormulaManager formulas, ProverEnvironment prover, ShutdownNotifier shutdown) throws Exception;
    }

    private static <T> T withSolver(long timeoutMillis, boolean javaAnalysis, Query<T> query) throws Exception {
        if (timeoutMillis < 0) throw new IllegalArgumentException("Negative solver timeout");
        try (var session = SolverBatch.acquire(javaAnalysis)) {
            long start = System.nanoTime();
            T result;
            try (var prover = session.context.newProverEnvironment(ProverOptions.GENERATE_MODELS)) {
                result = runQuery(query, session.context.getFormulaManager(), prover, session.shutdown, timeoutMillis);
            }
            // Release potentially large native arenas immediately after expensive queries.
            if (System.nanoTime() - start < TimeUnit.MILLISECONDS.toNanos(200)) session.allowReuse();
            return result;
        }
    }

    private static <T> T runQuery(Query<T> query, FormulaManager formulas, ProverEnvironment prover,
                                  ShutdownManager shutdown, long timeoutMillis) throws Exception {
        var notifier = shutdown.getNotifier();
        if (timeoutMillis == 0) return query.run(formulas, prover, notifier);

        // Both the Z3 context and prover listen for interrupts. The timer must
        // finish before either resource can be closed or another query started.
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
            InterruptedException interrupted = null;
            while (!timer.isTerminated()) {
                try {
                    timer.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
                } catch (InterruptedException e) {
                    interrupted = e;
                }
            }
            if (interrupted != null) throw interrupted;
        }
    }
}
