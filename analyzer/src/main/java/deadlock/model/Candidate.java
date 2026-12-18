package deadlock.model;

import java.util.List;
import java.util.Map;

/**
 * A prefix and either a pending cycle or the frontier of every live thread.
 * Each wakeup maps a WAIT event id to the NOTIFY or NOTIFY_ALL that selected it.
 */
public record Candidate(List<Integer> inputs, List<Step> prefix, List<Step> cycle,
                        List<Step> blocked, Map<Integer, Integer> wakeups) {
    public Candidate(List<Integer> inputs, List<Step> prefix, List<Step> cycle) {
        this(inputs, prefix, cycle, List.of(), Map.of());
    }

    public Candidate {
        inputs = List.copyOf(inputs);
        prefix = List.copyOf(prefix);
        cycle = List.copyOf(cycle);
        blocked = List.copyOf(blocked);
        wakeups = Map.copyOf(wakeups);
    }

    public record Step(int tid, Event.Kind kind, SourceSite site, int arg, int eventId) {
        public Step(int tid, Event.Kind kind, SourceSite site, int arg) {
            this(tid, kind, site, arg, -1);
        }
    }
}
