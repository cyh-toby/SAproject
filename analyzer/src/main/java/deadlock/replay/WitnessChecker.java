package deadlock.replay;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Candidate.Step;
import deadlock.model.Program;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/** Certifies an actual deadlock prefix directly against the normalized program. */
public final class WitnessChecker {
    private WitnessChecker() {}

    /** For a join, owner is the target thread and acquisition is null. */
    public record Wait(Step request, int owner, Step acquisition) {}

    public static List<Wait> check(Program program, Bounds bounds, Candidate candidate) {
        var machine = new ConcreteMachine(program, bounds, candidate.inputs());
        for (var step : candidate.prefix()) {
            machine.complete(step);
        }

        // Inspect only the ring. Other threads may be runnable, cut or already finished.
        var ring = candidate.cycle();
        if (ring.isEmpty()) {
            throw new IllegalArgumentException("Empty wait cycle");
        }
        var evidence = new ArrayList<Wait>();
        var members = new HashSet<Integer>();
        for (int i = 0; i < ring.size(); i++) {
            var request = ring.get(i);
            if (!members.add(request.tid())) {
                throw new IllegalArgumentException("Repeated cycle member at " + request);
            }
            machine.verify(request);
            Wait wait = machine.blocker(request);
            int next = ring.get((i + 1) % ring.size()).tid();
            if (wait == null || wait.owner() != next) {
                throw new IllegalArgumentException(request + " is not waiting for T" + next);
            }
            evidence.add(wait);
        }
        return List.copyOf(evidence);
    }
}
