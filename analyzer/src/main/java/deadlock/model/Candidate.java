package deadlock.model;

import java.util.List;

/** A proposed prefix and a ring of pending operations, still requiring concrete replay. */
public record Candidate(List<Integer> inputs, List<Step> prefix, List<Step> cycle) {
    public Candidate {
        inputs = List.copyOf(inputs);
        prefix = List.copyOf(prefix);
        cycle = List.copyOf(cycle);
    }

    public record Step(int tid, Event.Kind kind, SourceSite site, int arg, int eventId) {
        public Step(int tid, Event.Kind kind, SourceSite site, int arg) {
            this(tid, kind, site, arg, -1);
        }
    }
}
