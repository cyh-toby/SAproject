package deadlock.model;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static deadlock.model.Event.Kind.*;

/**
 * Guarded Java events in per-thread program order. Slot numbers below the entry
 * arity are user inputs. Each remaining slot denotes one dynamic shared read.
 * An array has one location per allocation, irrespective of its length.
 * Reference values are object numbers (zero for null) in 32-bit slots.
 * Negative JOIN keys stand for Thread objects whose possible starts are
 * resolved against the selected prefix, not the compiler's visitation order.
 */
public record SharedGraph(EventGraph graph, int readSlots, Map<Integer, Location> locations,
                          Map<Integer, List<Integer>> lateJoins, int removed, int merges) {
    public record Location(String name, Expr index, boolean reference) {
        public Location(String name, Expr index) { this(name, index, false); }
        public boolean array() { return index != null; }
    }

    public SharedGraph {
        locations = Map.copyOf(locations);
        lateJoins = Map.copyOf(lateJoins);
    }

    /** Reconstructed from a concrete prefix, never from the SMT read-from choices. */
    public record Access(String location, int source, boolean reference) {
        public Access(String location, int source) { this(location, source, false); }
    }

    public record Details(int readSlots, int removed, int merges, int candidates,
                          int refinedReads, Map<Integer, Access> accesses, int waitDepth) {
        public Details(int readSlots, int removed, int merges, int candidates,
                       int refinedReads, Map<Integer, Access> accesses) {
            this(readSlots, removed, merges, candidates, refinedReads, accesses, 1);
        }
        public Details {
            accesses = Map.copyOf(accesses);
        }
    }

    /**
     * Backward closure from ALL non-memory events (including cuts and loop costs).
     * A retained read demands every possible same-location write, including writes
     * by threads outside the cycle. Preserve the RHS evaluation even for dead stores:
     * the front end has already emitted its side effects and exception guards.
     */
    public SharedGraph slice() {
        if (locations.isEmpty()) return this;
        var work = new ArrayDeque<Expr>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Expr, Boolean>());
        var live = new HashSet<Integer>();
        var used = new HashSet<String>();
        var reads = new HashMap<Integer, Event>();
        var writes = new HashMap<String, List<Event>>();
        for (var e : graph.events()) {
            if (e.kind() == READ) reads.put(e.arg().value(), e);
            else if (e.kind() == WRITE) {
                writes.computeIfAbsent(locations.get(e.id()).name, k -> new ArrayList<>()).add(e);
            } else {
                work.push(e.guard());
                work.push(e.arg());
            }
        }
        while (!work.isEmpty()) {
            var expr = work.pop();
            if (!seen.add(expr)) continue;
            work.addAll(expr.args());
            if (expr.op() != Expr.Op.INPUT || expr.value() < graph.inputs().size()) continue;
            var read = reads.get(expr.value());
            if (!live.add(read.id())) continue;
            var location = locations.get(read.id());
            work.push(read.guard());
            if (location.array()) work.push(location.index);
            if (!used.add(location.name)) continue;
            for (var write : writes.getOrDefault(location.name, List.of())) {
                live.add(write.id());
                work.push(write.guard());
                work.push(write.arg());
                var target = locations.get(write.id());
                if (target.array()) work.push(target.index);
            }
        }
        if (live.size() == locations.size()) return this;
        var kept = new ArrayList<Event>();
        var loc = new HashMap<Integer, Location>();
        for (var e : graph.events()) {
            if (locations.containsKey(e.id()) && !live.contains(e.id())) continue;
            int id = kept.size();
            if (live.contains(e.id())) loc.put(id, locations.get(e.id()));
            kept.add(new Event(id, e.tid(), e.kind(), e.site(), e.guard(), e.arg(), e.unknown(), e.reason()));
        }
        return new SharedGraph(new EventGraph(graph.inputs(), kept, graph.threadCount(), graph.threads(), true),
                readSlots, loc, lateJoins, removed + graph.events().size() - kept.size(), merges);
    }
}
