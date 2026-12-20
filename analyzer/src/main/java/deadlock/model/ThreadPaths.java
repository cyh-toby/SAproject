package deadlock.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * One launch context in one lightweight query. Each row is the disjunction
 * of a thread's local alternatives. All rows use the SAME input vector.
 * The frontend certifies that alternatives cannot change sibling state.
 */
public final class ThreadPaths {
    // Ignore absolute event numbers, but retain sites for concrete witness replay.
    public record Action(Event.Kind kind, SourceSite site, int arg, boolean unknown, String reason) {
        public Action(Event event) {
            this(event.kind(), event.site(), event.arg().value(), event.unknown(), event.reason());
            if (event.guard() != Expr.ONE || event.arg().op() != Expr.Op.CONST) {
                throw new IllegalArgumentException("Expected an unconditional local event");
            }
        }

        public void emit(List<Event> events, int tid, Expr guard) {
            events.add(new Event(events.size(), tid, kind, site, guard, Expr.constant(arg), unknown, reason));
        }
    }

    public record Local(Expr guard, List<Action> actions, int instructions) {}

    private static final class Row {
        final List<Local> alternatives = new ArrayList<>();
        final Map<List<Action>, Expr> guards = new LinkedHashMap<>();
        Expr covered = Expr.ZERO;

        void add(Local local) {
            alternatives.add(local);
            guards.merge(local.actions(), local.guard(), Expr::or);
            covered = Expr.or(covered, local.guard());
        }
    }

    private final List<Row> rows = new ArrayList<>();
    private EventGraph first;
    private Expr launch;
    private Expr coverage;
    private int samples;
    private int cost;

    public int samples() { return samples; }
    public int threadCount() { return rows.size(); }
    public Expr launch() { return launch; }
    public Expr covered(int tid) { return rows.get(tid).covered; }
    public Expr latest(int tid) {
        var traces = rows.get(tid).alternatives;
        return traces.get(traces.size() - 1).guard();
    }

    public Local lookup(int tid, Predicate<Expr> matches) {
        if (rows.isEmpty()) return null;
        for (var local : rows.get(tid).alternatives) {
            if (matches.test(local.guard())) return local;
        }
        return null;
    }

    public boolean append(EventGraph graph, Expr context, List<Local> traces, int limit) {
        // Bound the whole batch by one expansion's instruction budget. This
        // also upper-bounds any one recombination. Reject before changing rows.
        int added = 0;
        for (var trace : traces) {
            if (trace != null) added += trace.instructions();
        }
        if (added > limit - cost) return false;
        if (first == null) {
            if (traces.stream().filter(t -> t.guard() != Expr.ONE).count() < 2) return false;
            first = graph;
            launch = context;
            for (int i = 0; i < traces.size(); i++) rows.add(new Row());
        }
        cost += added;
        coverage = launch;
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            var local = traces.get(i);
            if (local != null) row.add(local);
            coverage = Expr.and(coverage, row.covered);
        }
        samples++;
        return true;
    }

    /** With coverage asserted, exactly one trace per row is active. */
    public Program.JavaPath merged() {
        var events = new ArrayList<Event>();
        for (int tid = 0; tid < rows.size(); tid++) {
            var choices = rows.get(tid).guards;
            for (var entry : choices.entrySet()) {
                var guard = choices.size() == 1 ? Expr.ONE : entry.getValue();
                for (var action : entry.getKey()) action.emit(events, tid, guard);
            }
        }
        var graph = new EventGraph(first.inputs(), events, first.threadCount(), first.threads(), true);
        return new Program.JavaPath(graph, coverage);
    }
}
