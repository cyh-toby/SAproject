package deadlock.smt;

import deadlock.model.Event;
import deadlock.model.Expr;
import deadlock.model.SharedGraph;
import org.sosy_lab.common.ShutdownNotifier;
import org.sosy_lab.java_smt.api.BooleanFormula;
import org.sosy_lab.java_smt.api.BooleanFormulaManager;
import org.sosy_lab.java_smt.api.FormulaManager;
import org.sosy_lab.java_smt.api.IntegerFormulaManager;
import org.sosy_lab.java_smt.api.NumeralFormula.IntegerFormula;
import org.sosy_lab.java_smt.api.ProverEnvironment;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static deadlock.model.Event.Kind.READ;
import static deadlock.model.Event.Kind.WRITE;

/**
 * SC read-from on the very same logical clocks as locks and joins.
 * A read selects a timestamp of an eligible store (or the initial write).
 * Requiring that timestamp to dominate all eligible stores avoids a separate
 * "no intervening store" formula for every pair of candidate stores.
 */
final class SharedMemory {
    private record Access(Event event, Expr index, IntegerFormula time, BooleanFormula done) {}
    private record Summary(Access read, IntegerFormula latest, List<Access> writes) {}

    private final SharedGraph graph;
    private final ProverEnvironment prover;
    private final BooleanFormulaManager b;
    private final IntegerFormulaManager z;
    private final JavaInts ints;
    private final ShutdownNotifier shutdown;
    private final IntegerFormula initial;
    private final Map<String, List<Access>> writes = new HashMap<>();
    private final Map<String, List<Access>> accesses = new HashMap<>();
    private final Map<Integer, Event> births = new HashMap<>();
    private final List<Access> reads = new ArrayList<>();
    private final List<Summary> weak = new ArrayList<>();
    int candidates;
    int refinedReads;

    SharedMemory(SharedGraph graph, FormulaManager formulas, ProverEnvironment prover,
                 JavaInts ints, ShutdownNotifier shutdown) {
        this.graph = graph;
        this.prover = prover;
        this.ints = ints;
        this.shutdown = shutdown;
        b = formulas.getBooleanFormulaManager();
        z = formulas.getIntegerFormulaManager();
        initial = z.makeNumber(-1L - graph.graph().events().size());
    }

    void register(Event e, IntegerFormula time, BooleanFormula done) {
        if (graph.locations().isEmpty()) return;
        if (e.kind() == Event.Kind.CREATE) births.put(e.arg().value(), e);
        if (e.kind() != READ && e.kind() != WRITE) return;
        var loc = graph.locations().get(e.id());
        var a = new Access(e, loc.index(), time, done);
        accesses.computeIfAbsent(loc.name(), k -> new ArrayList<>()).add(a);
        if (e.kind() == READ) reads.add(a);
        else writes.computeIfAbsent(loc.name(), k -> new ArrayList<>()).add(a);
    }

    boolean synchronizationOnly() {
        return graph.locations().isEmpty() && graph.lateJoins().isEmpty();
    }

    private static boolean sameIndex(Expr a, Expr b) {
        return a == b || (a != null && b != null && a.op() == Expr.Op.CONST
                && b.op() == Expr.Op.CONST && a.value() == b.value());
    }

    private BooleanFormula earlier(Access w, Access r) {
        return b.and(w.done, z.lessThan(w.time, r.time));
    }

    // A Java task has one CREATE. Only use program order inside a thread
    // and the start edge from a parent to a child, never global event ids.
    private boolean precedes(Event a, Event b) {
        for (var cursor = b; cursor != null; cursor = births.get(cursor.tid())) {
            if (cursor.tid() == a.tid()) return a.id() < cursor.id();
        }
        return false;
    }

    // If the read executes, every unconditional store on its start chain
    // must have executed. The latest exact alias hides all its predecessors.
    private Access lastDefiniteWrite(Access read, List<Access> group) {
        Access last = null;
        for (var w : group) {
            if (w.event.guard() == Expr.ONE && sameIndex(w.index, read.index)
                    && precedes(w.event, read.event)
                    && (last == null || precedes(last.event, w.event))) last = w;
        }
        return last;
    }

    void encode() throws InterruptedException {
        for (var entry : accesses.entrySet()) {
            shutdown.shutdownIfNecessary();
            var group = entry.getValue();
            if (writes.containsKey(entry.getKey()) && group.stream()
                    .anyMatch(a -> a.event.tid() != group.get(0).event.tid())) {
                prover.addConstraint(z.distinct(group.stream().map(Access::time).toList()));
            }
        }
        for (var r : reads) {
            shutdown.shutdownIfNecessary();
            var group = writes.getOrDefault(graph.locations().get(r.event.id()).name(), List.of());
            var sources = new ArrayList<Access>();
            boolean summarized = false;
            var shadow = lastDefiniteWrite(r, group);
            for (var w : group) {
                if (precedes(r.event, w.event)) continue;
                if (shadow != null && precedes(w.event, shadow.event)) continue;
                // Known different constant subscripts cannot be a source even
                // in a large smashed array. Eliminate these before refinement.
                if (w.index != null && r.index != null && w.index.op() == Expr.Op.CONST
                        && r.index.op() == Expr.Op.CONST && w.index.value() != r.index.value()) continue;
                sources.add(w);
                summarized |= !sameIndex(w.index, r.index);
            }
            candidates += sources.size();
            if (sources.isEmpty()) {
                prover.addConstraint(b.implication(r.done, ints.equal(r.event.arg(), Expr.ZERO)));
                continue;
            }
            if (!summarized && sources.size() == 1) {
                // One definite alias: the sole write supplies the value iff
                // it completed before this read. No "latest" clock is needed.
                var w = sources.get(0);
                var stored = ints.equal(r.event.arg(), w.event.arg());
                var value = shadow != null ? stored
                        : b.ifThenElse(earlier(w, r), stored, ints.equal(r.event.arg(), Expr.ZERO));
                prover.addConstraint(b.implication(r.done, value));
                continue;
            }
            var latest = z.makeVariable("last_" + r.event.id());
            var choices = new ArrayList<BooleanFormula>();
            if (shadow == null) {
                choices.add(b.and(z.equal(latest, initial), ints.equal(r.event.arg(), Expr.ZERO)));
            }
            for (var w : sources) {
                shutdown.shutdownIfNecessary();
                var before = earlier(w, r);
                choices.add(b.and(before, z.equal(latest, w.time), ints.equal(r.event.arg(), w.event.arg())));
                // A definite alias always kills earlier stores. For a smashed
                // array a possible alias is a weak update until refinement.
                if (sameIndex(w.index, r.index)) {
                    prover.addConstraint(b.implication(b.and(r.done, before), z.lessOrEquals(w.time, latest)));
                }
            }
            prover.addConstraint(b.implication(r.done, b.or(choices)));
            if (summarized) weak.add(new Summary(r, latest, sources));
        }
    }

    boolean hasWeakUpdates() { return !weak.isEmpty(); }

    List<Integer> joinTargets(Event join) {
        return graph.lateJoins().get(join.arg().value());
    }

    /**
     * Reject spurious sources caused by array smashing, without allocating
     * elements or splitting by index. Enforce that a selected write aliases
     * the read, and that no more recent matching write has been skipped.
     */
    void refine() throws InterruptedException {
        for (var summary : weak) {
            refinedReads++;
            var r = summary.read;
            for (var w : summary.writes) {
                shutdown.shutdownIfNecessary();
                if (sameIndex(w.index, r.index)) continue;
                var equal = ints.equal(w.index, r.index);
                prover.addConstraint(b.implication(b.and(r.done, z.equal(summary.latest, w.time)), equal));
                prover.addConstraint(b.implication(b.and(r.done, earlier(w, r), equal),
                        z.lessOrEquals(w.time, summary.latest)));
            }
        }
    }
}
