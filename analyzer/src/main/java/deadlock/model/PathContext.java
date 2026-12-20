package deadlock.model;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Correspondence between one expansion's dense ids and one batch's stable ids.
 * A site includes the call chain and the loop history. An ordinal also separates
 * repeated visits to a site with the same coordinates (including synthetic sites).
 */
public final class PathContext {
    private record Site(int owner, SourceSite site, String category) {}
    private record Instance(Site site, int ordinal) {}

    static final class Registry {
        private final Map<Instance, Integer> threads = new HashMap<>();
        private final Map<Instance, Integer> objects = new HashMap<>();
    }

    private final Registry registry;
    private final boolean replay;
    private final Map<Site, Integer> visits = new HashMap<>();
    private final List<Integer> threads = new ArrayList<>(List.of(0));
    private final List<Integer> objects = new ArrayList<>(List.of(0));

    PathContext(Registry registry, boolean replay) {
        this.registry = registry;
        this.replay = replay;
    }

    private void bind(Site site, Map<Instance, Integer> table, List<Integer> dense) {
        var key = new Instance(site, visits.merge(site, 1, Integer::sum));
        // Replay never mutates the registry or reuses a symbolic trace.
        Integer id = replay ? table.get(key) : table.computeIfAbsent(key, k -> table.size() + 1);
        if (id == null) throw new IllegalStateException("Missing concrete context " + key);
        dense.add(id);
    }

    public void start(int parent, SourceSite site, String entry) {
        bind(new Site(thread(parent), site, "start:" + entry), registry.threads, threads);
    }

    public void allocate(int owner, SourceSite site, String type) {
        bind(new Site(thread(owner), site, "new:" + type), registry.objects, objects);
    }

    // Class objects, string literals and system streams are interned independently
    // of the first thread and instruction to touch them.
    public void singleton(String key) {
        bind(new Site(-1, null, key), registry.objects, objects);
    }

    public int thread(int tid) { return threads.get(tid); }
    public int object(int id) { return id < 0 ? -objects.get(-id) : objects.get(id); }

    public int argument(Event event) {
        int arg = event.arg().value();
        return switch (event.kind()) {
            case CREATE, JOIN -> thread(arg);
            case REQUIRE, RELEASE -> object(arg);
            default -> arg;
        };
    }

    private static Map<Integer, Integer> inverse(List<Integer> ids) {
        var result = new HashMap<Integer, Integer>();
        for (int i = 0; i < ids.size(); i++) {
            if (result.put(ids.get(i), i) != null) throw new IllegalStateException("Duplicate context");
        }
        return result;
    }

    private static int dense(Map<Integer, Integer> ids, int id) {
        var slot = ids.get(Math.abs(id));
        if (slot == null) throw new IllegalStateException("Inactive context " + id);
        return id < 0 ? -slot : slot;
    }

    private static Candidate.Step project(Candidate.Step step, Map<Integer, Integer> threads,
                                          Map<Integer, Integer> objects) {
        int arg = switch (step.kind()) {
            case CREATE, JOIN -> dense(threads, step.arg());
            case REQUIRE, RELEASE -> dense(objects, step.arg());
            default -> step.arg();
        };
        return new Candidate.Step(dense(threads, step.tid()), step.kind(), step.site(), arg);
    }

    public Candidate project(Candidate candidate) {
        if (!replay) throw new IllegalStateException("Projection requires concrete expansion");
        var tids = inverse(threads);
        var refs = inverse(objects);
        return new Candidate(candidate.inputs(), candidate.prefix().stream().map(s -> project(s, tids, refs)).toList(),
                candidate.cycle().stream().map(s -> project(s, tids, refs)).toList());
    }
}
