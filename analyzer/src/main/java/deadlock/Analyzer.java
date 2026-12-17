package deadlock;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.replay.WitnessChecker;
import deadlock.replay.JavaReplay;
import deadlock.smt.SmtEncoder;
import deadlock.symbolic.EventGraphBuilder;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** One analysis has its own event ids, symbolic state, solver and concrete replay. */
public final class Analyzer {
    private Analyzer() {}

    public enum Status { DEADLOCK, NO_DEADLOCK_WITHIN_BOUNDS, UNKNOWN }

    public record Result(Status status, String reason, EventGraph graph, Candidate witness,
                         List<WitnessChecker.Wait> waits, long elapsedNanos, long solverNanos) {}

    public static Result analyze(Program program, Bounds bounds) {
        return analyze(program, bounds, Map.of(), 0);
    }

    public static Result analyze(Program program, Bounds bounds, Map<Integer, Integer> fixedInputs,
                                 long timeoutMillis) {
        long start = System.nanoTime();
        long solverStart = 0;
        long solverTime = 0;
        EventGraph graph = null;
        String stage = "expansion";
        try {
            graph = program.javaExpansion() == null
                    ? new EventGraphBuilder(program, bounds).build(fixedInputs)
                    : program.javaExpansion().build(bounds, fixedInputs);
            // Pay for extra SAT checks only if unreachable creations might exhaust the cap.
            if (!graph.javaThreads() && graph.events().stream().anyMatch(e -> "MAX_THREADS".equals(e.reason()))) {
                var cache = new IdentityHashMap<Expr, Boolean>();
                graph = new EventGraphBuilder(program, bounds, (inputs, guard) ->
                        guard == Expr.ONE || guard != Expr.ZERO && cache.computeIfAbsent(guard,
                                g -> feasible(inputs, g, timeoutMillis))).build(fixedInputs);
            }
            stage = "SMT";
            solverStart = System.nanoTime();
            var result = SmtEncoder.solve(graph, bounds, timeoutMillis, fixedInputs);
            solverTime = System.nanoTime() - solverStart;
            if (result.candidate() != null) {
                stage = "witness replay";
                var waits = graph.javaThreads()
                        ? JavaReplay.check(graph, bounds, result.candidate())
                        : WitnessChecker.check(program, bounds, result.candidate());
                return new Result(Status.DEADLOCK, "", graph, result.candidate(), waits,
                        System.nanoTime() - start, solverTime);
            }
            var status = result.unknownReason() == null ? Status.NO_DEADLOCK_WITHIN_BOUNDS : Status.UNKNOWN;
            return new Result(status, result.unknownReason() == null ? "" : result.unknownReason(),
                    graph, null, List.of(), System.nanoTime() - start, solverTime);
        } catch (Exception | LinkageError e) {
            if (solverStart != 0 && solverTime == 0) solverTime = System.nanoTime() - solverStart;
            return new Result(Status.UNKNOWN, stage + " failed: " + e, graph, null,
                    List.of(), System.nanoTime() - start, solverTime);
        }
    }

    private static boolean feasible(List<EventGraph.Input> inputs, Expr guard, long timeoutMillis) {
        try {
            return SmtEncoder.feasible(inputs, guard, timeoutMillis);
        } catch (Exception e) {
            throw new IllegalStateException("Creation guard check failed: " + e, e);
        }
    }
}
