package deadlock.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

import static deadlock.model.Expr.*;
import static deadlock.model.Event.Kind.*;

/** A batch of guarded thread alternatives over a single input vector. */
public final class ThreadPaths {
    public record Action(Event.Kind kind, SourceSite site, int arg, boolean unknown, String reason) {
        public Action(Event event, PathContext context) {
            this(event.kind(), event.site(), context.argument(event), event.unknown(), event.reason());
        }

        void emit(List<Event> events, int tid, Expr guard) {
            if (guard != ZERO) events.add(new Event(events.size(), tid, kind, site, guard,
                    constant(arg), unknown, reason));
        }
    }

    public record Local(int tid, int parent, String entry, Expr guard, boolean hasChoices, List<Action> actions,
                        int instructions, PathEffects effects) {
        public boolean launches() {
            return actions.stream().anyMatch(a -> a.kind == CREATE);
        }
    }

    private static final class Row {
        final List<Local> alternatives = new ArrayList<>();
        Expr covered = ZERO;
        Expr created = ZERO;
        boolean hasChoices;

        void add(Local local) {
            alternatives.add(local);
            covered = or(covered, local.guard);
            hasChoices |= local.hasChoices;
        }
    }

    private final List<Row> rows = new ArrayList<>();
    private final PathContext.Registry registry;
    private final PathContext replay;
    private List<EventGraph.Input> inputs;
    private int samples;
    private int cost;
    private int threadLimit;

    public ThreadPaths() {
        registry = new PathContext.Registry();
        replay = null;
    }

    private ThreadPaths(PathContext.Registry registry) {
        this.registry = registry;
        replay = new PathContext(registry, true);
    }

    public ThreadPaths forReplay() { return new ThreadPaths(registry); }
    public boolean replaying() { return replay != null; }
    public PathContext context() { return replay == null ? new PathContext(registry, false) : replay; }
    public int samples() { return samples; }
    public int threadCount() { return rows.size(); }
    public boolean hasChoices(int tid) { return rows.get(tid).hasChoices; }
    public Expr covered(int tid) { return rows.get(tid).covered; }
    public Expr created(int tid) { return rows.get(tid).created; }
    public Expr latest(int tid) {
        var traces = rows.get(tid).alternatives;
        return traces.get(traces.size() - 1).guard;
    }

    public Local lookup(int tid, Predicate<Expr> matches) {
        if (tid < rows.size()) {
            for (var local : rows.get(tid).alternatives) {
                if (matches.test(local.guard)) return local;
            }
        }
        return null;
    }

    /** Commit a complete seed atomically. A failed probe never excludes inputs. */
    public boolean append(List<EventGraph.Input> parameters, List<Local> added, int limit, int maxThreads) {
        int extra = added.stream().mapToInt(Local::instructions).sum();
        if (extra > limit - cost || added.isEmpty()) return false;
        cost += extra;
        inputs = parameters;
        threadLimit = maxThreads;
        for (var trace : added) {
            while (rows.size() <= trace.tid) rows.add(new Row());
            rows.get(trace.tid).add(trace);
        }
        rows.get(0).created = ONE;
        for (var trace : added) {
            for (var action : trace.actions) {
                if (action.kind == CREATE) {
                    var child = rows.get(action.arg);
                    child.created = or(child.created, trace.guard);
                }
            }
        }
        samples++;
        return true;
    }

    public Program.JavaPath merged() {
        Expr coverage = ONE;
        Expr count = ONE;
        var traces = new ArrayList<Local>();
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            // No path is required for a child whose parent does not start it.
            coverage = and(coverage, or(not(row.created), row.covered));
            if (i != 0 && rows.size() > threadLimit) count = of(Op.ADD, count, row.created);
            traces.addAll(row.alternatives);
        }
        // Leave over-budget recombinations for ordinary expansion (which emits
        // a reachable MAX_THREADS gap). Never assert this on the outer domain.
        if (rows.size() > threadLimit) coverage = and(coverage, of(Op.LE, count, constant(threadLimit)));
        return compile(traces, coverage);
    }

    public Program.JavaPath compile(List<Local> traces, Expr coverage) {
        var dependencies = new PathEffects.Dependencies();
        var descriptions = new ArrayList<EventGraph.ThreadInstance>();
        for (int tid = 0; tid < rows.size(); tid++) {
            var trace = rows.get(tid).alternatives.get(0);
            descriptions.add(new EventGraph.ThreadInstance(tid, trace.parent, trace.entry, List.of()));
        }
        for (var trace : traces) dependencies.add(trace.effects, trace.guard);
        var graph = new Graph();
        boolean conflict = false;
        for (var trace : traces) {
            var cuts = dependencies.conflicts(trace.effects);
            conflict |= !cuts.isEmpty();
            graph.add(trace, cuts);
        }
        EventGraph before = null;
        if (conflict) {
            var early = new Graph();
            for (var trace : traces) early.add(trace, dependencies.beforeWrites(trace.effects));
            before = early.build(descriptions);
        }
        return new Program.JavaPath(graph.build(descriptions), coverage, before);
    }

    private record Stop(SourceSite site, String reason) {}

    /** Even alternatives with different interference guards can share actions.
     * Place one optional CUT per distinct diagnostic before the affected action. */
    private static final class Sequence {
        Expr enabled = ZERO;
        final Map<Integer, Map<Stop, Expr>> cuts = new HashMap<>();

        void include(Expr guard, List<PathEffects.Cut> stops) {
            enabled = or(enabled, guard);
            for (var cut : stops) {
                cuts.computeIfAbsent(cut.offset(), k -> new LinkedHashMap<>())
                        .merge(new Stop(cut.site(), cut.reason()), and(guard, cut.guard()), Expr::or);
            }
        }

        void emit(List<Event> events, int tid, List<Action> actions) {
            for (int i = 0; i < actions.size(); i++) {
                for (var entry : cuts.getOrDefault(i, Map.of()).entrySet()) {
                    var stop = entry.getKey();
                    new Action(CUT, stop.site, 0, true, stop.reason).emit(events, tid, entry.getValue());
                }
                actions.get(i).emit(events, tid, enabled);
            }
        }
    }

    private final class Graph {
        private final Map<Integer, Map<List<Action>, Sequence>> choices = new LinkedHashMap<>();

        void add(Local trace, List<PathEffects.Cut> cuts) {
            choices.computeIfAbsent(trace.tid, k -> new LinkedHashMap<>())
                    .computeIfAbsent(trace.actions, k -> new Sequence()).include(trace.guard, cuts);
        }

        EventGraph build(List<EventGraph.ThreadInstance> descriptions) {
            var events = new ArrayList<Event>();
            choices.forEach((tid, paths) -> paths.forEach((actions, sequence) -> sequence.emit(events, tid, actions)));
            return new EventGraph(inputs, events, rows.size(), descriptions, true);
        }
    }
}
