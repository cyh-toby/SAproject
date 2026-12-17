package deadlock.bench;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Exhaustive reference for finite, straight-line scripts, independent of Tai-e,
 * the symbolic event graph, Z3 and the analyzer's concrete replay interpreter.
 * Script thread 0 starts alive; every other id has a unique creation site.
 */
record ScheduleOracle(List<List<Action>> scripts) {
    enum Kind { REQUIRE, RELEASE, CREATE, JOIN, EXIT }
    record Action(Kind kind, int arg, int passedHandle) {}
    record Answer(boolean deadlock, int states) {}
    record Move(int tid, Kind kind, int arg) {}

    static Action take(int lock) { return new Action(Kind.REQUIRE, lock, 0); }
    static Action drop(int lock) { return new Action(Kind.RELEASE, lock, 0); }
    static Action start(int child) { return start(child, 0); }
    static Action start(int child, int handle) { return new Action(Kind.CREATE, child, handle); }
    static Action join(int child) { return new Action(Kind.JOIN, child, 0); }

    static ScheduleOracle parseThreads(String text) {
        return new ScheduleOracle(Arrays.stream(text.split(" / ")).map(ScheduleOracle::script).toList());
    }

    private static Action parse(String op) {
        int target = Integer.parseInt(op.substring(1));
        return switch (op.charAt(0)) {
            case '+' -> take(target);
            case '-' -> drop(target);
            case 'C' -> start(target);
            case 'J' -> join(target);
            default -> throw new IllegalArgumentException(op);
        };
    }

    private static List<Action> script(String text) {
        if (text.equals(".")) return List.of();
        return Arrays.stream(text.split(" ")).map(ScheduleOracle::parse).toList();
    }

    private static final int ABSENT = -1;
    private static final int ENDED = -2;
    private static final Action EXIT = new Action(Kind.EXIT, 0, 0);

    // A complete state key. The scripts have no shared data or mutable handles.
    private record State(List<Integer> pc, Map<Integer, Integer> owners) {}

    private State initial() {
        var pc = new ArrayList<>(Collections.nCopies(scripts.size(), ABSENT));
        pc.set(0, 0);
        return new State(pc, Map.of());
    }

    private Action next(State s, int tid) {
        int pc = s.pc.get(tid);
        if (pc < 0) return null;
        var code = scripts.get(tid);
        return pc == code.size() ? EXIT : code.get(pc);
    }

    private Integer blocker(State s, Action op) {
        return switch (op.kind) {
            case REQUIRE -> s.owners.get(op.arg); // includes self-wait
            case JOIN -> {
                int target = s.pc.get(op.arg);
                if (target == ABSENT) throw new IllegalStateException("Join before create");
                yield target == ENDED ? null : op.arg;
            }
            default -> null;
        };
    }

    private State advance(State s, int tid, Action op) {
        var pc = new ArrayList<>(s.pc);
        pc.set(tid, pc.get(tid) + 1);
        var owners = new HashMap<>(s.owners);
        switch (op.kind) {
            case CREATE -> {
                if (pc.set(op.arg, 0) != ABSENT) throw new IllegalStateException("Duplicate create");
            }
            case REQUIRE -> owners.put(op.arg, tid);
            case RELEASE -> {
                if (!owners.remove(op.arg, tid)) throw new IllegalStateException("Release by non-owner");
            }
            case EXIT -> pc.set(tid, ENDED); // never release on exit
            case JOIN -> { }
        }
        return new State(pc, owners);
    }

    Answer search() {
        var pending = new ArrayDeque<State>();
        var visited = new HashSet<State>();
        pending.add(initial());
        int examined = 0;
        while (!pending.isEmpty()) {
            var state = pending.remove();
            if (!visited.add(state)) continue;
            examined++;
            var waits = new HashMap<Integer, Integer>();
            for (int tid = 0; tid < scripts.size(); tid++) {
                var op = next(state, tid);
                if (op == null) continue;
                var owner = blocker(state, op);
                if (owner == null) pending.add(advance(state, tid, op));
                else waits.put(tid, owner);
            }
            // Check at every prefix, including states with unrelated enabled actions.
            for (Integer start : waits.keySet()) {
                var path = new HashSet<Integer>();
                for (Integer t = start; t != null; t = waits.get(t)) {
                    if (!path.add(t)) return new Answer(true, examined);
                }
            }
        }
        return new Answer(false, examined);
    }

    /** Verify even the reported schedule against the original source-level script. */
    boolean accepts(List<Move> prefix, List<Move> cycle) {
        var state = initial();
        var roles = new HashMap<Integer, Integer>();
        roles.put(0, 0);
        for (var step : prefix) {
            Integer role = roles.get(step.tid);
            if (role == null) return false;
            var expected = next(state, role);
            if (expected == null || blocker(state, expected) != null || expected.kind != step.kind) return false;
            if (step.kind == Kind.CREATE && roles.putIfAbsent(step.arg, expected.arg) != null) return false;
            if (argument(step, roles) != expected.arg) return false;
            state = advance(state, role, expected);
        }
        var seen = new HashSet<Integer>();
        for (int i = 0; i < cycle.size(); i++) {
            var step = cycle.get(i);
            Integer role = roles.get(step.tid);
            if (role == null || !seen.add(role)) return false;
            var expected = next(state, role);
            if (expected == null || expected.kind != step.kind || expected.arg != argument(step, roles)) return false;
            Integer owner = blocker(state, expected);
            var successor = cycle.get((i + 1) % cycle.size());
            if (owner == null || !owner.equals(roles.get(successor.tid))) return false;
        }
        return !cycle.isEmpty();
    }

    private static int argument(Move move, Map<Integer, Integer> roles) {
        return switch (move.kind) {
            case CREATE, JOIN -> roles.getOrDefault(move.arg, ABSENT);
            default -> move.arg;
        };
    }
}
