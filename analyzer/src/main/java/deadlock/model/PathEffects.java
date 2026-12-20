package deadlock.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static deadlock.model.Expr.*;

/** Lightweight provenance only. No heap values or read-from choices enter the solver. */
public final class PathEffects {
    public record Cell(int object, String field) {}
    public record Point(int tid, int tick) {}
    public record Link(Point after, Point predecessor) {}
    public record Store(Cell cell, Point at, Expr index, int offset, SourceSite site) {}
    public record Decision(Cell cell, Point read, Point source, Expr index, int offset,
                           SourceSite site, SourceSite readSite) {}

    private final List<Link> links = new ArrayList<>();
    private final List<Store> stores = new ArrayList<>();
    private final List<Decision> decisions = new ArrayList<>();

    public void link(Point after, Point predecessor) { links.add(new Link(after, predecessor)); }
    public void store(Store store) { stores.add(store); }
    public void decide(Decision use) { decisions.add(use); }

    private record Guarded<T>(Expr guard, T value) {}
    record Cut(int offset, Expr guard, SourceSite site, String reason) {}

    /** Build after collecting alternatives: a writer and a reader need never
     * have occurred together in any exploration seed. */
    static final class Dependencies {
        private final Map<Cell, Map<Store, Expr>> writes = new HashMap<>();
        private final Map<Cell, Expr> observed = new HashMap<>();
        private final Set<Point> predecessors = new HashSet<>();
        private final Map<Integer, List<Guarded<Link>>> incoming = new HashMap<>();
        private final Map<Point, Map<Point, Expr>> histories = new HashMap<>();

        void add(PathEffects effects, Expr guard) {
            for (var edge : effects.links) {
                predecessors.add(edge.predecessor);
                incoming.computeIfAbsent(edge.after.tid, k -> new ArrayList<>()).add(new Guarded<>(guard, edge));
            }
            for (var store : effects.stores) {
                writes.computeIfAbsent(store.cell, k -> new LinkedHashMap<>()).merge(store, guard, Expr::or);
            }
            for (var use : effects.decisions) observed.merge(use.cell, guard, Expr::or);
        }

        // With the input fixed this reduces to LightMemory.history. Within a
        // thread ticks are totally ordered. Traverse only the guarded start/join
        // edges backwards. Simple paths suffice even for cyclic joins.
        private Map<Point, Expr> history(Point end) {
            var past = new HashMap<Point, Expr>();
            Map<Point, Expr> frontier = Map.of(end, ONE);
            var visited = new HashSet<Point>();
            for (int i = 0; i <= predecessors.size() && !frontier.isEmpty(); i++) {
                var next = new HashMap<Point, Expr>();
                for (var item : frontier.entrySet()) {
                    var point = item.getKey();
                    if (visited.contains(point)) continue;
                    past.merge(point, item.getValue(), Expr::or);
                    for (var arc : incoming.getOrDefault(point.tid, List.of())) {
                        if (arc.value.after.tick > point.tick) continue;
                        var guard = and(item.getValue(), arc.guard);
                        if (guard != ZERO) next.merge(arc.value.predecessor, guard, Expr::or);
                    }
                }
                // Only unconditionally visited vertices can be pruned across
                // levels. The finite path-length bound uses the number of distinct predecessors.
                for (var p : frontier.keySet()) if (past.get(p) == ONE) visited.add(p);
                frontier = next;
            }
            return past;
        }

        private Expr before(Point start, Point end) {
            if (end == null) return ZERO;
            if (start.tid == end.tid && start.tick <= end.tick) return ONE;
            Expr result = ZERO;
            for (var e : histories.computeIfAbsent(end, this::history).entrySet()) {
                var point = e.getKey();
                if (point.tid == start.tid && start.tick <= point.tick) result = or(result, e.getValue());
            }
            return result;
        }

        List<Cut> conflicts(PathEffects effects) {
            var cuts = new ArrayList<Cut>();
            for (var use : effects.decisions) {
                for (var writer : writes.getOrDefault(use.cell, Map.of()).entrySet()) {
                    var w = writer.getKey();
                    if (w.at.tid == use.read.tid || w.at.equals(use.source)) continue;
                    Expr guard = writer.getValue();
                    if (use.index != null) guard = and(guard, of(Op.EQ, use.index, w.index));
                    if (guard == ZERO) continue;
                    guard = and(guard, not(before(w.at, use.source)));
                    guard = and(guard, not(before(use.read, w.at)));
                    if (guard == ZERO) continue;
                    var where = use.index == null ? use.cell.field : "array #" + use.cell.object;
                    cuts.add(new Cut(use.offset, guard, use.site, "decision depends on shared " + where
                            + " read by T" + use.read.tid + " at " + use.readSite
                            + ", possibly written by T" + w.at.tid + " at " + w.site));
                }
            }
            return cuts;
        }

        List<Cut> beforeWrites(PathEffects effects) {
            var cuts = new ArrayList<Cut>();
            Set<Cell> seen = new HashSet<>();
            for (var store : effects.stores) {
                var guard = observed.get(store.cell);
                if (guard != null && seen.add(store.cell)) {
                    cuts.add(new Cut(store.offset, guard, store.site, "prefix before shared write"));
                }
            }
            return cuts;
        }
    }
}
