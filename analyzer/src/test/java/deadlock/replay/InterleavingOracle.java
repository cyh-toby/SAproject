package deadlock.replay;

import deadlock.model.Bounds;
import deadlock.model.Candidate.Step;
import deadlock.model.Event.Kind;
import deadlock.model.Program;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;

/** Exhaustive reference for tiny, supported programs with fixed inputs. No SMT or event graph. */
public record InterleavingOracle(Program program, Bounds bounds, List<Integer> inputs) {
    public boolean hasDeadlock() {
        return search(new ArrayList<>());
    }

    private boolean search(List<Step> prefix) {
        // Rebuild state for each prefix so sibling schedules cannot share mutable frames.
        var machine = new ConcreteMachine(program, bounds, inputs);
        prefix.forEach(machine::complete);
        var enabled = new ArrayList<Step>();
        var waits = new HashMap<Integer, Integer>();
        for (int tid = 0; tid < machine.threadCount(); tid++) {
            if (!machine.alive(tid)) continue;
            Step next = machine.next(tid, machine.threadCount());
            var blocker = machine.blocker(next);
            if (blocker != null) {
                waits.put(tid, blocker.owner());
            } else if (next.kind() != Kind.CUT) {
                enabled.add(next);
            }
        }
        // A subset can be deadlocked even while the rest of the program is runnable.
        for (int start : waits.keySet()) {
            var path = new HashSet<Integer>();
            for (Integer tid = start; tid != null; tid = waits.get(tid)) {
                if (!path.add(tid)) return true;
            }
        }
        for (Step step : enabled) {
            prefix.add(step);
            if (search(prefix)) return true;
            prefix.remove(prefix.size() - 1);
        }
        return false;
    }
}
