package deadlock.frontend.taie;

import deadlock.model.Event;
import deadlock.model.Expr;
import deadlock.model.PathContext;
import deadlock.model.PathEffects;
import deadlock.model.SourceSite;
import pascal.taie.language.type.Type;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static deadlock.frontend.taie.JavaHeap.*;
import static deadlock.model.Event.Kind.CUT;
import static deadlock.model.Expr.Op.EQ;

/**
 * Lightweight pass only. A thread sees a snapshot at start and its own updates.
 * These values are provisional. Before the schedule query, invalidate the first
 * decision in each thread that could have used a different value. No shared
 * read becomes a free input or a scheduling event.
 */
final class LightMemory {
    private record Cell(Ref owner, String field) {} // null field denotes an array
    private record Point(int tid, int tick) {}
    private record Edge(int after, Point predecessor) {}
    private record Write(Point point, Expr index, Object value, Write previous, SourceSite site, int nextEvent) {}
    private record Read(Cell cell, Point point, Expr index, Write source, SourceSite site) {}
    private record Use(int tid, int nextEvent, SourceSite site, Read read) {}

    // Keep provenance outside Expr. Two separate reads may both provisionally
    // evaluate to ZERO, and even a constant-folded expression can depend on both.
    private record Value(LightMemory memory, Object raw, Read read, Value left, Value right) {}

    private final JavaDecisions path;
    private final List<Event> events;
    private final List<Map<Cell, Write>> views = new ArrayList<>();
    private final List<List<Edge>> incoming = new ArrayList<>();
    private final Map<Point, int[]> histories = new HashMap<>();
    private final Map<Cell, Map<Integer, List<Write>>> writers = new HashMap<>();
    private final List<Use> uses = new ArrayList<>();
    private final Set<Value> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private JavaExpansion.Task current;
    private int tick;
    private PathContext context;
    private PathEffects effects;
    private int firstEvent;

    LightMemory(JavaDecisions path, List<Event> events) {
        this.path = path;
        this.events = events;
        views.add(new HashMap<>());
        incoming.add(new ArrayList<>());
    }

    void enter(JavaExpansion.Task task) {
        current = task;
        tick = 0;
        seen.clear();
    }

    void record(PathContext context, PathEffects effects) {
        this.context = context;
        this.effects = effects;
        firstEvent = events.size();
    }

    private PathEffects.Point point(Point p) {
        return new PathEffects.Point(context.thread(p.tid), p.tick);
    }

    private PathEffects.Cell cell(Cell c) {
        return new PathEffects.Cell(context.object(c.owner.id), c.field);
    }

    void start(int child) {
        if (child != views.size()) throw new IllegalStateException("Unexpected child id");
        views.add(new HashMap<>(views.get(current.tid)));
        incoming.add(new ArrayList<>());
        var start = point();
        incoming.get(child).add(new Edge(0, start));
        if (effects != null) effects.link(new PathEffects.Point(context.thread(child), 0), point(start));
    }

    void join(int child) {
        // Only actions *after* the join depend on the child's exit.
        incoming.get(current.tid).add(new Edge(++tick, new Point(child, Integer.MAX_VALUE)));
        if (effects != null) effects.link(new PathEffects.Point(context.thread(current.tid), tick),
                new PathEffects.Point(context.thread(child), Integer.MAX_VALUE));
    }

    // Ticks are ordered only within a thread. Cross-thread edges are explicit.
    private Point point() {
        return new Point(current.tid, ++tick);
    }

    void write(Ref owner, String field, Expr index, Object value) {
        var cell = new Cell(owner, field);
        var view = views.get(current.tid);
        var w = new Write(point(), index, value, index == null ? null : view.get(cell), current.site, events.size());
        view.put(cell, w);
        if (views.size() > 1) {
            if (effects != null) effects.store(new PathEffects.Store(cell(cell), point(w.point),
                    index, events.size() - firstEvent, current.site));
            writers.computeIfAbsent(cell, k -> new HashMap<>())
                    .computeIfAbsent(current.tid, k -> new ArrayList<>()).add(w);
        }
    }

    Object read(Ref owner, String field, Expr index, Type type) {
        var cell = new Cell(owner, field);
        var source = views.get(current.tid).get(cell);
        while (source != null && index != null && !path.test(Expr.of(EQ, index, source.index))) {
            source = source.previous;
        }
        Object value = source != null ? source.value : owner.commandLine
                ? owner.argument(index, path) : defaultValue(type);
        if (views.size() == 1) return value;
        var read = new Read(cell, point(), index, source, current.site);
        return new Value(this, raw(value), read, value instanceof Value v ? v : null, null);
    }

    static Object raw(Object value) {
        return value instanceof Value v ? v.raw : value;
    }

    /** A pure calculation transports dependencies without requiring a stable value. */
    static Object derived(Object result, Object a, Object b) {
        Value x = a instanceof Value v ? v : null;
        Value y = b instanceof Value v ? v : null;
        if (x == null && y == null) return result;
        return new Value(x != null ? x.memory : y.memory, result, null, x, y);
    }

    /** Branches, addresses, dispatch, synchronization and exception checks. */
    static Object use(Object value) {
        if (!(value instanceof Value v)) return value;
        v.memory.observe(v);
        return v.raw;
    }

    private void observe(Value root) {
        if (seen.contains(root)) return;
        var work = new ArrayDeque<Value>();
        work.push(root);
        while (!work.isEmpty()) {
            var v = work.pop();
            if (!seen.add(v)) continue;
            if (v.read != null) {
                uses.add(new Use(current.tid, events.size(), current.site, v.read));
                if (effects != null) {
                    var r = v.read;
                    effects.decide(new PathEffects.Decision(cell(r.cell), point(r.point),
                            r.source == null ? null : point(r.source.point), r.index,
                            events.size() - firstEvent, current.site, r.site));
                }
            }
            if (v.left != null) work.push(v.left);
            if (v.right != null) work.push(v.right);
        }
    }

    /** Program order plus transitive start/join edges, independent of task visitation order. */
    private int[] past(Point point) {
        return histories.computeIfAbsent(point, this::history);
    }

    private int[] history(Point point) {
        var known = new int[views.size()];
        var work = new ArrayDeque<Point>();
        work.push(point);
        while (!work.isEmpty()) {
            var p = work.pop();
            if (known[p.tid] >= p.tick) continue;
            known[p.tid] = p.tick;
            for (var edge : incoming.get(p.tid)) {
                if (edge.after <= p.tick) work.push(edge.predecessor);
            }
        }
        return known;
    }

    private Write interference(Read read) {
        var byThread = writers.get(read.cell);
        if (byThread == null) return null;
        int[] overwritten = null;
        for (var entry : byThread.entrySet()) {
            if (entry.getKey() == read.point.tid) continue;
            for (var w : entry.getValue()) {
                if (w == read.source) continue;
                if (read.index != null && read.index.op() == Expr.Op.CONST && w.index.op() == Expr.Op.CONST
                        && read.index.value() != w.index.value()) continue;
                if (read.source != null) {
                    if (overwritten == null) overwritten = past(read.source.point);
                    if (overwritten[w.point.tid] >= w.point.tick) continue;
                }
                // Each writer's stores are in program order. If this one
                // follows the read, so does the entire remaining suffix.
                if (past(w.point)[read.point.tid] >= read.point.tick) break;
                // Record symbolic alias choices in this seed's path predicate.
                if (read.index != null && !path.test(Expr.of(EQ, read.index, w.index))) continue;
                return w;
            }
        }
        return null;
    }

    record Traces(List<Event> validated, List<Event> beforeWrites) {}

    /**
     * All tasks have been explored. For any first deviation from the provisional
     * traces the responsible write must already occur in those traces, before
     * that deviation. Cut at use, not at load: effects between the two survive.
     */
    Traces validate() {
        if (writers.isEmpty() || uses.isEmpty()) return new Traces(events, null);
        var cuts = new HashMap<Integer, Event>();
        for (var use : uses) {
            if (cuts.containsKey(use.tid)) continue;
            var read = use.read;
            var w = interference(read);
            if (w == null) continue;
            String where = read.index == null ? read.cell.field : "array #" + read.cell.owner.id;
            String reason = "decision depends on shared " + where + " read by T" + read.point.tid
                    + " at " + read.site + ", possibly written by T" + w.point.tid + " at " + w.site;
            cuts.put(use.tid, new Event(use.nextEvent, use.tid, CUT, use.site, Expr.ONE, Expr.ZERO, true, reason));
        }
        if (cuts.isEmpty()) return new Traces(events, null);
        return new Traces(truncate(cuts), beforeWrites());
    }

    // A cycle can prevent the very store which made a decision uncertain.
    // Also try a prefix in which no post-start store to a decision input
    // has happened. Include dependencies *beyond* the first uncertain use.
    // This restriction can prove a witness only, never absence of a cycle.
    private List<Event> beforeWrites() {
        var cuts = new HashMap<Integer, Event>();
        var visited = new HashSet<Cell>();
        for (var use : uses) {
            var cell = use.read.cell;
            if (!visited.add(cell)) continue;
            var byThread = writers.get(cell);
            if (byThread == null) continue;
            byThread.forEach((tid, stores) -> {
                var first = stores.get(0);
                var prior = cuts.get(tid);
                if (prior == null || prior.id() > first.nextEvent) {
                    cuts.put(tid, new Event(first.nextEvent, tid, CUT, first.site, Expr.ONE, Expr.ZERO,
                            true, "prefix before shared write"));
                }
            });
        }
        return truncate(cuts);
    }

    private List<Event> truncate(Map<Integer, Event> cuts) {
        var kept = new ArrayList<Event>();
        for (var e : events) {
            var cut = cuts.get(e.tid());
            if (cut != null && e.id() > cut.id()) continue;
            var next = cut != null && e.id() == cut.id() ? cut : e;
            kept.add(new Event(kept.size(), next.tid(), next.kind(), next.site(), next.guard(),
                    next.arg(), next.unknown(), next.reason()));
        }
        return kept;
    }
}
