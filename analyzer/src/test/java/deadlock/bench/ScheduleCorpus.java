package deadlock.bench;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;

import static deadlock.bench.ScheduleOracle.*;

/** Lock, start and join shapes shared between Java generation and the archived model. */
final class ScheduleCorpus {
    static List<Case> generateCases(boolean full, int extra, long seed) {
        var corpus = new ScheduleCorpus();
        corpus.generate(full, extra, seed);
        return List.copyOf(corpus.cases);
    }

    record Case(String family, String owner, String name, ScheduleOracle left, ScheduleOracle right) {
        String signature() { return "<generated." + owner + ": void " + name + "(int)>"; }
    }

    private final List<Case> cases = new ArrayList<>();
    private final Set<List<ScheduleOracle>> shapes = new HashSet<>();

    private static List<Action> pair(int a, int b) { return List.of(take(a), take(b), drop(b), drop(a)); }
    private static List<Action> crossed(int a, int b) { return List.of(take(a), take(b), drop(a), drop(b)); }
    private static List<Action> separate(int a, int b) { return List.of(take(a), drop(a), take(b), drop(b)); }
    private static List<Action> single(int lock) { return List.of(take(lock), drop(lock)); }

    @SafeVarargs
    private final void add(String family, List<Action>... rows) {
        var script = new ScheduleOracle(List.of(rows));
        add(family, script, script);
    }

    private void add(String family, ScheduleOracle left, ScheduleOracle right) {
        // Root is always 0, then roles are numbered in creation order. Normalize
        // first-use lock labels jointly across both branches to deduplicate renamings.
        var labels = new HashMap<Integer, Integer>();
        if (!shapes.add(List.of(normalize(left, labels), normalize(right, labels)))) return;
        int index = cases.size();
        cases.add(new Case(family, "Schedules" + index / 256, family + "_" + index, left, right));
    }

    private static ScheduleOracle normalize(ScheduleOracle input, Map<Integer, Integer> labels) {
        return new ScheduleOracle(input.scripts().stream().map(row -> row.stream().map(a -> switch (a.kind()) {
            case REQUIRE, RELEASE -> new Action(a.kind(),
                    labels.computeIfAbsent(a.arg(), ignored -> labels.size() + 1), 0);
            default -> a;
        }).toList()).toList());
    }

    private void generate(boolean full, int extra, long seed) {
        var ab = pair(1, 2);
        var ba = pair(2, 1);
        var both = List.of(start(1), start(2));
        var serial = List.of(start(1), join(1), start(2));
        add("reentry", List.of(take(1), take(1)));
        add("reentry", separate(1, 1));
        add("exitedOwner", List.of(start(1), join(1), take(1)), List.of(take(1)));
        add("siblings", both, ab, ba);
        add("siblings", both, ab, ab);
        add("serialized", serial, ab, ba);
        add("joinWindow", List.of(take(1), start(1), join(1), drop(1)), single(1));
        add("joinWindow", List.of(take(1), start(1), drop(1), join(1)), single(1));
        add("forwarded", List.of(take(1), start(1), start(2, 1), join(2), drop(1)),
                single(1), List.of(join(1)));
        add("nested", List.of(take(1), start(1), join(1), drop(1)), List.of(start(2), join(2)), single(1));
        add("partialRing", List.of(start(1), start(2), start(3), start(4)), ab, pair(2, 3), pair(3, 1), single(4));
        add("guard", new ScheduleOracle(List.of(both, ab, ab)), new ScheduleOracle(List.of(both, ba, ba)));
        add("guard", new ScheduleOracle(List.of(both, ab, ab)), new ScheduleOracle(List.of(both, ab, ba)));
        if (full) {
            var workers = List.of(ab, ba, crossed(1, 2), crossed(2, 1), separate(1, 2), separate(2, 1),
                    single(1), single(2), separate(1, 1), separate(2, 2), List.of(take(1)), List.of(take(2)),
                    List.of(take(1), take(1)), List.of(take(2), take(2)));
            for (var a : workers) {
                for (var b : workers) {
                    add("siblings", both, a, b);
                    add("serialized", serial, a, b);
                }
            }
            // Insert CREATE and JOIN into every ordered pair of gaps, including the same gap.
            for (var parent : List.of(ab, crossed(1, 2), separate(1, 2))) {
                for (int create = 0; create <= parent.size(); create++) {
                    for (int wait = create; wait <= parent.size(); wait++) {
                        var actions = new ArrayList<>(parent);
                        actions.add(wait, join(1));
                        actions.add(create, start(1));
                        for (var child : workers) add("joinWindow", actions, child);
                    }
                }
            }
            for (var child : workers) {
                for (int lock : List.of(1, 2)) {
                    for (var parent : List.of(
                            List.of(take(lock), start(1), join(1), drop(lock)),
                            List.of(start(1), take(lock), join(1), drop(lock)),
                            List.of(take(lock), start(1), drop(lock), join(1)))) {
                        add("nested", parent, List.of(start(2), join(2)), child);
                        add("nested", parent, List.of(start(2)), child);
                        add("nested", parent, List.of(take(3 - lock), start(2), join(2), drop(3 - lock)), child);
                    }
                    for (var parent : List.of(
                            List.of(take(lock), start(1), start(2, 1), join(2), drop(lock)),
                            List.of(start(1), start(2, 1), take(lock), join(2), drop(lock)),
                            List.of(take(lock), start(1), start(2, 1), drop(lock), join(2)))) {
                        add("forwarded", parent, child, List.of(join(1)));
                        add("forwarded", parent, child, List.of(take(3 - lock), join(1), drop(3 - lock)));
                    }
                }
            }
            rings(3);
            rings(4);
            // Both threads observe the same sign of x. Combining mismatched arms is unsound.
            for (var a : workers.subList(0, 6)) {
                for (var b : workers.subList(0, 6)) {
                    add("guard", new ScheduleOracle(List.of(both, ab, a)), new ScheduleOracle(List.of(both, ba, b)));
                }
            }
        }
        var random = new SplittableRandom(seed);
        int goal = Math.addExact(cases.size(), extra);
        int collisions = 0;
        while (cases.size() < goal) {
            int previous = cases.size();
            add("random", List.of(start(1), start(2), start(3), join(1)),
                    randomRow(random), randomRow(random), randomRow(random));
            if (previous == cases.size() && ++collisions > Math.max(1000, extra * 10L)) {
                throw new IllegalArgumentException("Cannot generate " + extra + " distinct random protocols");
            }
        }
    }

    private void rings(int n) {
        int combinations = n == 3 ? 27 : 81;
        for (int mask = 0; mask < combinations; mask++) {
            var rows = new ArrayList<List<Action>>();
            rows.add(List.of(start(1), start(2), start(3), start(4)));
            int digits = mask;
            for (int a = 1; a <= n; a++, digits /= 3) {
                int b = a % n + 1;
                rows.add(switch (digits % 3) {
                    case 0 -> pair(a, b);
                    case 1 -> pair(b, a);
                    default -> separate(a, b);
                });
            }
            if (n == 3) rows.add(single(4)); // An unrelated runnable worker may coexist with the cycle.
            var script = new ScheduleOracle(rows);
            add(n == 3 ? "partialRing" : "ring", script, script);
        }
    }

    private static List<Action> randomRow(SplittableRandom random) {
        var held = new ArrayList<Integer>();
        var row = new ArrayList<Action>();
        for (int i = 0; i < 3; i++) {
            int lock;
            do { lock = random.nextInt(1, 5); } while (held.contains(lock));
            row.add(take(lock));
            held.add(lock);
            if (random.nextBoolean()) row.add(drop(held.remove(random.nextInt(held.size()))));
        }
        while (!held.isEmpty()) row.add(drop(held.remove(random.nextInt(held.size()))));
        return row;
    }
}
