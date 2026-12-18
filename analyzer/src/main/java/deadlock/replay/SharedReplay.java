package deadlock.replay;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.SharedGraph;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static deadlock.model.Event.Kind.*;

/**
 * Interpret guards and stores at the proposed times. Shared read slots start
 * unbound. Only an actual read of the concrete replay heap can populate one.
 * The separate Java lock checker then checks the projection onto synchronization.
 */
public final class SharedReplay {
    public record Checked(List<WitnessChecker.Wait> waits, Map<Integer, SharedGraph.Access> accesses) {}
    private record Store(int event, int value) {}

    private final SharedGraph compiled;
    private final Bounds bounds;
    private final List<List<Event>> locals = new ArrayList<>();
    private final int[] pc;
    private final boolean[] alive;
    private final boolean[] started;
    private final List<Integer> values;
    private final Map<Expr, Integer> evaluated = new IdentityHashMap<>();
    private final Map<String, Store> memory = new HashMap<>();
    private final Map<Integer, SharedGraph.Access> accesses = new HashMap<>();
    private final List<Event> sync = new ArrayList<>();
    private final List<Candidate.Step> prefix = new ArrayList<>();

    private SharedReplay(SharedGraph compiled, Bounds bounds, List<Integer> inputs) {
        this.compiled = compiled;
        this.bounds = bounds;
        var g = compiled.graph();
        if (g.inputs().size() != inputs.size()) throw new IllegalArgumentException("Incorrect entry arity");
        for (int i = 0; i < inputs.size(); i++) {
            if (g.inputs().get(i).bool() && inputs.get(i) != 0 && inputs.get(i) != 1) {
                throw new IllegalArgumentException("Invalid boolean argument " + i);
            }
        }
        values = new ArrayList<>(inputs);
        values.addAll(Collections.nCopies(compiled.readSlots(), null));
        pc = new int[g.threadCount()];
        alive = new boolean[g.threadCount()];
        started = new boolean[g.threadCount()];
        started[0] = alive[0] = true;
        for (int t = 0; t < pc.length; t++) locals.add(new ArrayList<>());
        for (var e : g.events()) locals.get(e.tid()).add(e);
    }

    public static Checked check(SharedGraph compiled, Bounds bounds, Candidate witness) {
        var run = new SharedReplay(compiled, bounds, witness.inputs());
        for (var step : witness.prefix()) run.execute(step, false);
        for (var step : witness.cycle()) run.execute(step, true);
        for (var step : witness.blocked()) run.execute(step, true);
        var g = compiled.graph();
        var concrete = new EventGraph(g.inputs(), run.sync, g.threadCount(), g.threads(), true);
        var projection = new Candidate(witness.inputs(), run.prefix, witness.cycle(),
                witness.blocked(), witness.wakeups());
        return new Checked(JavaReplay.check(concrete, bounds, projection), Map.copyOf(run.accesses));
    }

    private int eval(Expr expression) {
        return expression.evaluate(values, evaluated);
    }

    private Event next(int thread) {
        var events = locals.get(thread);
        boolean afterWait = pc[thread] > 0 && events.get(pc[thread] - 1).kind() == WAIT;
        while (pc[thread] < events.size()) {
            var e = events.get(pc[thread]++);
            if (eval(e.guard()) == 0) continue;
            // No heap access or no-op join can slip through the projection
            // between a wait and the reacquisition that lets Java code resume.
            if (afterWait && e.kind() != REACQUIRE) {
                throw new IllegalArgumentException("Missing reacquisition on T" + thread);
            }
            return e;
        }
        throw new IllegalArgumentException("No further event on T" + thread);
    }

    private void execute(Candidate.Step step, boolean pending) {
        if (step.tid() < 0 || step.tid() >= alive.length || !alive[step.tid()]) {
            throw new IllegalArgumentException("Event on inactive thread " + step);
        }
        if (step.site().calls().size() > bounds.maxCallDepth()) {
            throw new IllegalArgumentException("Call depth exceeded at " + step);
        }
        var e = next(step.tid());
        if (e.id() != step.eventId() || e.kind() != step.kind() || !e.site().equals(step.site())) {
            throw new IllegalArgumentException("Unexpected " + step + " instead of " + e.site());
        }
        if (e.kind() == JOIN && compiled.lateJoins().containsKey(e.arg().value())) {
            int target = -1;
            for (int id : compiled.lateJoins().get(e.arg().value())) {
                if (!started[id]) continue;
                if (target >= 0) throw new IllegalArgumentException("Repeated thread start");
                target = id;
            }
            if (target != step.arg()) throw new IllegalArgumentException("Wrong join target");
            if (target < 0) {
                if (pending) throw new IllegalArgumentException("Cannot block on an unstarted thread");
                return;
            }
        } else if (e.kind() != READ && eval(e.arg()) != step.arg()) {
            throw new IllegalArgumentException("Incorrect event value at " + e.site());
        }
        if (e.kind() == READ || e.kind() == WRITE) {
            if (pending) throw new IllegalArgumentException("A shared access cannot block");
            var loc = compiled.locations().get(e.id());
            String address = loc.name() + (loc.array() ? "[" + eval(loc.index()) + "]" : "");
            if (e.kind() == WRITE) {
                memory.put(address, new Store(e.id(), eval(e.arg())));
                accesses.put(e.id(), new SharedGraph.Access(address, -1, loc.reference()));
            } else {
                var source = memory.getOrDefault(address, new Store(-1, 0));
                if (values.set(e.arg().value(), source.value) != null) throw new IllegalArgumentException("Repeated read");
                if (source.value != step.arg()) throw new IllegalArgumentException("Incorrect read at " + e.site());
                accesses.put(e.id(), new SharedGraph.Access(address, source.event, loc.reference()));
            }
        } else {
            if (!pending && e.kind() == CREATE) started[step.arg()] = alive[step.arg()] = true;
            if (!pending && e.kind() == EXIT) alive[e.tid()] = false;
            // The witness refers to original ids, even after filtering heap operations.
            sync.add(new Event(e.id(), e.tid(), e.kind(), e.site(), Expr.ONE,
                    Expr.constant(step.arg()), e.unknown(), e.reason()));
            if (!pending) prefix.add(step);
        }
    }
}
