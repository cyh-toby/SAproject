package deadlock.model;

import java.util.List;

/**
 * Topological order of a guarded DAG. Filtering by tid and true guards gives the
 * unique local trace for a fixed input, prior to choosing a scheduling prefix.
 */
public record EventGraph(List<Input> inputs, List<Event> events, int threadCount,
                         List<ThreadInstance> threads, boolean javaThreads) {
    public EventGraph(List<Input> inputs, List<Event> events, int threadCount, List<ThreadInstance> threads) {
        this(inputs, events, threadCount, threads, false);
    }

    public EventGraph(List<Input> inputs, List<Event> events, int threadCount) {
        this(inputs, events, threadCount, List.of());
    }

    public EventGraph {
        inputs = List.copyOf(inputs);
        events = List.copyOf(events);
        threads = List.copyOf(threads);
    }

    public record Input(String name, boolean bool) {
        // A synthetic solver variable, never a positional argument.
        public static final Input ARG_COUNT = new Input("args.length", false);
    }

    public record ThreadInstance(int tid, int parent, String entry, List<Expr> args) {
        public ThreadInstance { args = List.copyOf(args); }
    }
}
