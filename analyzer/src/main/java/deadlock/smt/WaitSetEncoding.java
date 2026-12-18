package deadlock.smt;

import deadlock.model.Event;
import deadlock.model.Expr;
import org.sosy_lab.common.ShutdownNotifier;
import org.sosy_lab.java_smt.api.BooleanFormula;
import org.sosy_lab.java_smt.api.BooleanFormulaManager;
import org.sosy_lab.java_smt.api.FormulaManager;
import org.sosy_lab.java_smt.api.IntegerFormulaManager;
import org.sosy_lab.java_smt.api.Model;
import org.sosy_lab.java_smt.api.NumeralFormula.IntegerFormula;
import org.sosy_lab.java_smt.api.ProverEnvironment;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static deadlock.model.Event.Kind.*;

/** SC monitor wait sets. No timeouts, interruption or spontaneous wakeups. */
final class WaitSetEncoding {
    private record Action(Event event, IntegerFormula time, BooleanFormula done) {}
    private record Wait(Action enter, IntegerFormula wake) {}
    private static final class Monitor {
        final List<Wait> waits = new ArrayList<>();
        final List<Action> signals = new ArrayList<>();
    }

    private final Map<Integer, Monitor> monitors = new HashMap<>();
    private final Map<Integer, Wait> pending = new HashMap<>();
    private final ProverEnvironment prover;
    private final ShutdownNotifier shutdown;
    private final BooleanFormulaManager b;
    private final IntegerFormulaManager z;
    private final IntegerFormula horizon;

    WaitSetEncoding(FormulaManager formulas, ProverEnvironment prover, ShutdownNotifier shutdown) {
        this.prover = prover;
        this.shutdown = shutdown;
        b = formulas.getBooleanFormulaManager();
        z = formulas.getIntegerFormulaManager();
        horizon = z.makeNumber(0);
    }

    /** Registration and release are one action. Resumption is a new acquisition. */
    BooleanFormula register(Event e, IntegerFormula time, BooleanFormula done) throws InterruptedException {
        if (e.arg().op() != Expr.Op.CONST || e.arg().value() <= 0) {
            throw new IllegalArgumentException("Expected a concrete Java monitor at " + e.site());
        }
        var monitor = monitors.computeIfAbsent(e.arg().value(), k -> new Monitor());
        var action = new Action(e, time, done);
        if (e.kind() == WAIT) {
            var wait = new Wait(action, z.makeVariable("wake_" + e.id()));
            monitor.waits.add(wait);
            if (pending.put(e.tid(), wait) != null) throw new IllegalArgumentException("Unpaired wait");
        } else if (e.kind() == REACQUIRE) {
            var wait = pending.remove(e.tid());
            if (wait == null || wait.enter.event.arg().value() != e.arg().value()
                    || wait.enter.event.guard() != e.guard()) {
                throw new IllegalArgumentException("Mismatched wait return at " + e.site());
            }
            var notified = z.lessThan(wait.wake, horizon);
            prover.addConstraint(b.implication(done, b.and(notified, z.lessThan(wait.wake, time))));
            return notified;
        } else monitor.signals.add(action);
        return null;
    }

    void encode() throws InterruptedException {
        if (!pending.isEmpty()) throw new IllegalArgumentException("Missing wait return");
        for (var monitor : monitors.values()) {
            if (monitor.waits.isEmpty()) continue;
            // A monitor serializes its wait-set operations. An unfinished event
            // already has a distinct positive placeholder in PrefixEncoding.
            if (monitor.signals.size() > 1) {
                prover.addConstraint(z.distinct(monitor.signals.stream().map(Action::time).toList()));
            }
            for (var wait : monitor.waits) {
                shutdown.shutdownIfNecessary();
                var choices = new ArrayList<BooleanFormula>();
                choices.add(z.equal(wait.wake, horizon)); // still asleep or never entered
                for (var n : monitor.signals) {
                    if (n.event.tid() == wait.enter.event.tid()) continue;
                    choices.add(b.and(wait.enter.done, n.done,
                            z.lessThan(wait.enter.time, n.time), z.equal(wait.wake, n.time)));
                }
                prover.addConstraint(b.or(choices));
            }
            for (var n : monitor.signals) encodeSignal(n, monitor.waits);
        }
    }

    private void encodeSignal(Action n, List<Wait> waits) throws InterruptedException {
        boolean all = n.event.kind() == NOTIFY_ALL;
        var selected = all ? null : z.makeVariable("selected_" + n.event.id());
        var present = new ArrayList<BooleanFormula>();
        var matches = new ArrayList<BooleanFormula>();
        for (var w : waits) {
            shutdown.shutdownIfNecessary();
            if (n.event.tid() == w.enter.event.tid()) continue;
            // Just before n: already waiting, not yet removed by any earlier
            // signal. wake == H also satisfies this test for a completed n.
            var eligible = b.and(w.enter.done, z.lessThan(w.enter.time, n.time),
                    z.lessOrEquals(n.time, w.wake));
            var chosen = z.equal(w.wake, n.time);
            if (all) {
                prover.addConstraint(b.implication(b.and(n.done, eligible), chosen));
            } else {
                present.add(eligible);
                matches.add(chosen);
                // One integer selector enforces uniqueness without pairwise exclusions.
                prover.addConstraint(b.implication(chosen, z.equal(selected, z.makeNumber(w.enter.event.id()))));
            }
        }
        if (!all && !present.isEmpty()) {
            prover.addConstraint(b.implication(b.and(n.done, b.or(present)), b.or(matches)));
        }
    }

    Map<Integer, Integer> decode(Model model) throws InterruptedException {
        var result = new HashMap<Integer, Integer>();
        for (var monitor : monitors.values()) {
            if (monitor.waits.isEmpty()) continue;
            var signals = new HashMap<BigInteger, Integer>();
            for (var n : monitor.signals) signals.put(model.evaluate(n.time), n.event.id());
            for (var w : monitor.waits) {
                shutdown.shutdownIfNecessary();
                var t = model.evaluate(w.wake);
                if (t.signum() < 0) result.put(w.enter.event.id(), signals.get(t));
            }
        }
        return result;
    }
}
