package deadlock.report;

import deadlock.Analyzer.Result;
import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Candidate.Step;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;

import java.io.PrintStream;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.StringJoiner;

public final class Report {
    private Report() {}

    // An isolated worker stages its report until the supervisor accepts it.
    public static final String WORKER_REPORT = "deadlock.workerReport";

    public static void print(PrintStream out, String entry, Bounds bounds,
                             Map<Integer, Integer> fixed, Result result) {
        out.println(result.status() + "  " + entry);
        out.printf("MAX_CALL_DEPTH=%d  MAX_TOTAL_LOOP_ITERATIONS=%d  MAX_THREAD_DEPTH=%d  MAX_THREADS=%d%n",
                bounds.maxCallDepth(), bounds.maxIterations(), bounds.maxThreadDepth(), bounds.maxThreads());
        if (!fixed.isEmpty()) out.println("Fixed arguments (zero-based): " + fixed);
        if (!result.reason().isEmpty()) out.println("Reason: " + result.reason());
        var graph = result.graph();
        if (graph == null) return;
        int lengthIndex = graph.inputs().indexOf(EventGraph.Input.ARG_COUNT);
        if (graph.javaThreads()) {
            if (result.shared() != null) {
                var stats = result.shared();
                out.printf("Java shared heap  memory=SC  arrays=smashed  inputs=%d  read slots=%d%n",
                        graph.inputs().size(), stats.readSlots());
                out.printf("Guarded merges=%d  sliced accesses=%d  candidate writes=%d  refined array reads=%d%n",
                        stats.merges(), stats.removed(), stats.candidates(), stats.refinedReads());
                if (graph.events().stream().anyMatch(e -> e.kind() == Event.Kind.WAIT || e.kind().signals())) {
                    out.printf("Monitor waits: no interrupts, timeouts or spurious wakeups. Pure wait-loop depth=%d%n",
                            stats.waitDepth());
                }
            } else out.printf("Java symbolic seeds checked=%d  inputs=%d%n", result.javaPaths(), graph.inputs().size());
            if (entry.endsWith(" main(java.lang.String[])>")) {
                out.println(lengthIndex >= 0 ? "Symbolic args.length and decimal int arguments"
                        : "Decimal int argument count=" + graph.inputs().size());
            }
            if (result.javaPaths() > 1) out.println(result.witness() == null
                    ? "Graph below describes one checked input region." : "Graph below uses the witness input.");
        }
        var events = graph.events();
        out.printf(Locale.ROOT, "Potential threads=%d  events=%d  ITE=%d  analysis=%.1fms  SMT=%.1fms%n",
                graph.threadCount(), events.size(), iteCount(events),
                result.elapsedNanos() / 1e6, result.solverNanos() / 1e6);
        if (result.witness() != null) {
            var witness = result.witness();
            var input = new StringJoiner(", ", "Input: ", "  H=0  replay OK");
            int count = lengthIndex < 0 ? witness.inputs().size() : witness.inputs().get(lengthIndex);
            for (int i = 0; i < witness.inputs().size(); i++) {
                if (i >= count && i != lengthIndex) continue;
                var parameter = graph.inputs().get(i);
                input.add(parameter.name() + "=" + witness.inputs().get(i));
            }
            out.println(graph.javaThreads() && graph.inputs().isEmpty() ? "H=0  event replay OK" : input);
            if (graph.javaThreads() && !graph.inputs().isEmpty()) {
                var ordered = new StringJoiner(" ", "Input values: ", "");
                int known = lengthIndex < 0 ? count : Math.min(count, lengthIndex);
                for (int i = 0; i < known; i++) ordered.add(witness.inputs().get(i).toString());
                if (known < count) ordered.add("[append " + (count - known) + " zeroes]");
                if (count == 0) ordered.add("(no arguments)");
                out.println(ordered);
            }
            int sequence = -witness.prefix().size();
            var values = new IdentityHashMap<Expr, Integer>();
            var recipients = recipients(witness);
            for (Step step : witness.prefix()) {
                String description = operation(step, graph.javaThreads());
                if (step.kind() == Event.Kind.WAIT) description += " e" + step.eventId();
                if (step.kind().signals()) {
                    var selected = recipients.get(step.eventId());
                    description += " e" + step.eventId() + (selected == null
                            ? " -> no waiters (lost notification)" : " -> woke " + selected);
                }
                if (result.shared() != null && (step.kind() == Event.Kind.READ || step.kind() == Event.Kind.WRITE)) {
                    var access = result.shared().accesses().get(step.eventId());
                    String value = access.reference() ? (step.arg() == 0 ? "null" : "object #" + step.arg())
                            : Integer.toString(step.arg());
                    description += " e" + step.eventId() + " " + access.location() + " = " + value;
                    if (step.kind() == Event.Kind.READ) {
                        description += access.source() < 0 ? " from initial" : " from e" + access.source();
                    }
                }
                if (step.kind() == Event.Kind.CREATE && !graph.threads().isEmpty()) {
                    var child = graph.threads().get(step.arg());
                    var args = child.args().stream().map(e -> e.evaluate(witness.inputs(), values)).toList();
                    description += " " + child.entry() + (graph.javaThreads() ? "" : " args=" + args);
                }
                out.printf("%4d  T%d  %s  %s%n", sequence++, step.tid(), description, step.site());
            }
            if (witness.blocked().isEmpty()) printCycle(out, result);
            else printGlobal(out, witness);
        }
        long iterations = events.stream().filter(e -> e.kind() == Event.Kind.ITER).count();
        if (iterations > bounds.maxIterations()) {
            out.printf("Global ITER constraint: total completed across all threads <= %d (%d potential)%n",
                    bounds.maxIterations(), iterations);
        }
        for (Event e : events) {
            if (e.kind() == Event.Kind.CUT && !Event.WAIT_DEPTH.equals(e.reason())) {
                out.printf("Potential CUT T%d  %s  %s  guard=%s%n", e.tid(), e.site(),
                        e.reason(), formatGuard(e.guard(), 4, graph.inputs().size()));
            }
        }
    }

    private static Map<Integer, StringJoiner> recipients(Candidate witness) {
        if (witness.wakeups().isEmpty()) return Map.of();
        var recipients = new HashMap<Integer, StringJoiner>();
        for (var step : witness.prefix()) {
            if (step.kind() != Event.Kind.WAIT) continue;
            var signal = witness.wakeups().get(step.eventId());
            if (signal != null) recipients.computeIfAbsent(signal, k -> new StringJoiner(", "))
                    .add("T" + step.tid() + " (wait e" + step.eventId() + ")");
        }
        return recipients;
    }

    private static void printCycle(PrintStream out, Result result) {
        var cycle = new StringBuilder("Cycle: T" + result.witness().cycle().get(0).tid());
        boolean javaThreads = result.graph().javaThreads();
        for (var wait : result.waits()) {
            Step request = wait.request();
            String label = wait.acquisition() == null ? "join" : "lock " + request.arg();
            if (javaThreads && wait.acquisition() != null) label = resource(request);
            cycle.append(" --").append(label).append("--> T").append(wait.owner());
            out.printf("   H  T%d  %s  %s  -> T%d%s%n", request.tid(), operation(request, javaThreads),
                    request.site(), wait.owner(), wait.acquisition() == null ? ""
                            : " acquired at " + wait.acquisition().site());
        }
        out.println(cycle);
    }

    private static void printGlobal(PrintStream out, Candidate witness) {
        var owners = new HashMap<Integer, Integer>();
        var lastWait = new HashMap<Integer, Integer>();
        for (var step : witness.prefix()) {
            if (step.kind().acquires()) owners.put(step.arg(), step.tid());
            if (step.kind().releases()) owners.remove(step.arg());
            if (step.kind() == Event.Kind.WAIT) lastWait.put(step.tid(), step.eventId());
        }
        out.printf("Global blockage: all %d live threads blocked%n", witness.blocked().size());
        for (var step : witness.blocked()) {
            String reason;
            if (step.kind() == Event.Kind.JOIN) {
                reason = "awaiting exit of T" + step.arg();
            } else if (step.kind() == Event.Kind.REACQUIRE) {
                var wait = lastWait.get(step.tid());
                var signal = witness.wakeups().get(wait);
                reason = signal == null ? "wait e" + wait + " still awaiting notification"
                        : "notified by e" + signal + ", monitor held by T" + owners.get(step.arg());
            } else {
                reason = "held by T" + owners.get(step.arg());
            }
            out.printf("   H  T%d  %s  %s  -> %s%n", step.tid(), operation(step, true), step.site(), reason);
        }
    }

    private static String resource(Step step) {
        return step.arg() < 0 ? "ReentrantLock #" + -step.arg() : "monitor #" + step.arg();
    }

    private static String operation(Step step, boolean javaThreads) {
        return switch (step.kind()) {
            case CREATE, JOIN -> javaThreads && step.arg() == -1 ? "JOIN(unstarted)"
                    : step.kind() + "(T" + step.arg() + ")";
            case REQUIRE, RELEASE, WAIT, REACQUIRE, NOTIFY, NOTIFY_ALL ->
                    step.kind() + "(" + (javaThreads ? resource(step) : step.arg()) + ")";
            default -> step.kind().name();
        };
    }

    private static String formatGuard(Expr expr, int depth, int arity) {
        if (expr.op() == Expr.Op.CONST) return Integer.toString(expr.value());
        if (expr.op() == Expr.Op.INPUT) return expr.value() < arity
                ? "arg" + expr.value() : "read" + (expr.value() - arity);
        if (depth == 0) return "...";
        var args = new StringJoiner(",", expr.op() + "(", ")");
        for (var child : expr.args()) args.add(formatGuard(child, depth - 1, arity));
        return args.toString();
    }

    private static int iteCount(List<Event> events) {
        var seen = new IdentityHashMap<Expr, Boolean>();
        var work = new ArrayDeque<Expr>();
        for (var event : events) {
            work.push(event.guard());
            work.push(event.arg());
        }
        int count = 0;
        while (!work.isEmpty()) {
            Expr e = work.pop();
            if (seen.put(e, true) != null) continue;
            if (e.op() == Expr.Op.ITE) count++;
            work.addAll(e.args());
        }
        return count;
    }
}
