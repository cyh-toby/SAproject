package deadlock;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.SharedGraph;
import deadlock.replay.SharedReplay;
import deadlock.replay.WitnessChecker;
import deadlock.replay.JavaReplay;
import deadlock.smt.SmtEncoder;
import deadlock.symbolic.EventGraphBuilder;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** One analysis has its own event ids, symbolic state, solver and concrete replay. */
public final class Analyzer {
    private Analyzer() {}

    public enum Status { DEADLOCK, GLOBAL_BLOCKED, NO_DEADLOCK_WITHIN_BOUNDS, UNKNOWN }

    public record Result(Status status, String reason, EventGraph graph, Candidate witness,
                         List<WitnessChecker.Wait> waits, long elapsedNanos, long solverNanos, int javaPaths,
                         SharedGraph.Details shared) {
        public Result(Status status, String reason, EventGraph graph, Candidate witness,
                      List<WitnessChecker.Wait> waits, long elapsedNanos, long solverNanos, int javaPaths) {
            this(status, reason, graph, witness, waits, elapsedNanos, solverNanos, javaPaths, null);
        }

        public Result(Status status, String reason, EventGraph graph, Candidate witness,
                      List<WitnessChecker.Wait> waits, long elapsedNanos, long solverNanos) {
            this(status, reason, graph, witness, waits, elapsedNanos, solverNanos, 0);
        }
    }

    public static Result analyze(Program program, Bounds bounds) {
        return analyze(program, bounds, Map.of(), 0);
    }

    public static Result analyzeShared(Program program, Bounds bounds) {
        return analyzeShared(program, bounds, Map.of(), 0);
    }

    public static Result analyzeShared(Program program, Bounds bounds, Map<Integer, Integer> fixed,
                                       long timeoutMillis) {
        long start = System.nanoTime();
        EventGraph graph = null;
        String stage = "Shared Java expansion and SMT";
        try {
            var search = SmtEncoder.solveShared(program.javaExpansion(), bounds, timeoutMillis, fixed);
            long solver = System.nanoTime() - start - search.expansionNanos();
            var compiled = search.compiled();
            graph = compiled.graph();
            var candidate = search.result().candidate();
            String reason = search.result().unknownReason();
            var status = reason == null ? Status.NO_DEADLOCK_WITHIN_BOUNDS : Status.UNKNOWN;
            List<WitnessChecker.Wait> waits = List.of();
            Map<Integer, SharedGraph.Access> accesses = Map.of();
            if (candidate != null) {
                stage = "Shared Java replay";
                if (fixed.entrySet().stream().anyMatch(e -> !candidate.inputs().get(e.getKey()).equals(e.getValue()))
                        || program.javaExpansion().domainFor(fixed)
                        .evaluate(candidate.inputs(), new IdentityHashMap<>()) == 0) {
                    throw new IllegalArgumentException("Witness violates entry constraints");
                }
                var replay = SharedReplay.check(compiled, bounds, candidate);
                waits = replay.waits();
                accesses = replay.accesses();
                status = candidate.blocked().isEmpty() ? Status.DEADLOCK : Status.GLOBAL_BLOCKED;
            }
            var details = new SharedGraph.Details(compiled.readSlots(), compiled.removed(), compiled.merges(),
                    search.candidates(), search.refinedReads(), accesses, search.waitDepth());
            return new Result(status, reason == null ? "" : reason, graph, candidate, waits,
                    System.nanoTime() - start, solver, 0, details);
        } catch (Exception | LinkageError e) {
            return new Result(Status.UNKNOWN, stage + " failed: " + e, graph, null, List.of(),
                    System.nanoTime() - start, 0);
        }
    }

    public static Result analyze(Program program, Bounds bounds, Map<Integer, Integer> fixedInputs,
                                 long timeoutMillis) {
        long start = System.nanoTime();
        long solverStart = 0;
        long solverTime = 0;
        EventGraph graph = null;
        String stage = "expansion";
        try {
            if (program.javaExpansion() != null) {
                stage = "Java symbolic execution and SMT";
                solverStart = System.nanoTime();
                var search = SmtEncoder.solveJava(program.javaExpansion(), bounds, timeoutMillis, fixedInputs);
                solverTime = System.nanoTime() - solverStart - search.expansionNanos();
                graph = search.graph();
                var candidate = search.result().candidate();
                if (candidate != null) {
                    stage = "Java input and witness replay";
                    var concrete = new HashMap<Integer, Integer>();
                    for (int i = 0; i < candidate.inputs().size(); i++) concrete.put(i, candidate.inputs().get(i));
                    if (!concrete.entrySet().containsAll(fixedInputs.entrySet())
                            || program.javaExpansion().domainFor(fixedInputs)
                                    .evaluate(candidate.inputs(), new IdentityHashMap<>()) == 0) {
                        throw new IllegalArgumentException("Witness violates the entry constraints");
                    }
                    // Re-execute the Java IR with constants, including all captured values,
                    // then verify the proposed interleaving against those fresh local traces.
                    var replay = program.javaExpansion().builder().build(bounds, concrete, candidate.inputs());
                    if (replay.guard() != Expr.ONE) throw new IllegalStateException("Incomplete concretization");
                    graph = search.beforeWrites() ? replay.beforeWrites() : replay.graph();
                    if (graph == null) throw new IllegalStateException("Missing pre-write trace during replay");
                    var waits = JavaReplay.check(graph, bounds, candidate);
                    return new Result(Status.DEADLOCK, "", graph, candidate, waits,
                            System.nanoTime() - start, solverTime, search.paths());
                }
                String reason = search.result().unknownReason();
                return new Result(reason == null ? Status.NO_DEADLOCK_WITHIN_BOUNDS : Status.UNKNOWN,
                        reason == null ? "" : reason, graph, null, List.of(),
                        System.nanoTime() - start, solverTime, search.paths());
            }
            graph = new EventGraphBuilder(program, bounds).build(fixedInputs);
            // Pay for extra SAT checks only if unreachable creations might exhaust the cap.
            if (graph.events().stream().anyMatch(e -> "MAX_THREADS".equals(e.reason()))) {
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
                var waits = WitnessChecker.check(program, bounds, result.candidate());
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
