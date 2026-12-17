package deadlock.bench;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import static deadlock.bench.SharedProgram.Op;

/**
 * Concrete sequential consistency reference. Each transition executes one
 * operation from one enabled thread. No IR, analyzer events, SMT or symbolic
 * expressions participate. The finite templates never reenter a lock.
 */
record SharedOracle(SharedProgram program, int input) {
    private static final int NONE = -1, ENDED = -2;
    private record Cursor(int pc, int saved) {}
    private record State(List<Cursor> cursors, int a, int b, int data, boolean ready) {}
    record Answer(int cycle, int states, boolean canTerminate) {}

    Answer search() {
        var initial = initial();
        var reached = new HashSet<State>();
        var queue = new ArrayDeque<State>();
        reached.add(initial);
        queue.add(initial);
        boolean canTerminate = false;
        int cycle = 0;
        while (!queue.isEmpty()) {
            var s = queue.remove();
            var waits = new int[s.cursors.size()];
            Arrays.fill(waits, NONE);
            boolean finished = true;
            for (int t = 0; t < waits.length; t++) {
                int pc = s.cursors.get(t).pc;
                if (pc < 0) continue;
                finished = false;
                Op op = next(s, t);
                waits[t] = blocker(s, op);
                if (waits[t] == t) throw new AssertionError("Unexpected recursive acquire");
                if (waits[t] != NONE) continue;
                var next = step(s, t, op);
                if (reached.add(next)) queue.add(next);
            }
            if (finished) canTerminate = true;
            // Check for a local cycle even if an independent thread can still run.
            for (int t = 0; t < waits.length; t++) {
                int owner = waits[t];
                for (int hops = 1; owner != NONE && hops <= waits.length; hops++) {
                    if (owner == t) {
                        if (cycle != 0 && cycle != hops) throw new AssertionError("Multiple expected ring sizes");
                        cycle = hops;
                        break;
                    }
                    owner = waits[owner];
                }
            }
        }
        if (!canTerminate && cycle == 0) throw new AssertionError("Stuck without a cycle");
        return new Answer(cycle, reached.size(), canTerminate);
    }

    private State initial() {
        var start = new Cursor(0, 0);
        var inactive = new Cursor(NONE, 0);
        return new State(List.of(start, inactive, inactive), NONE, NONE, 0, false);
    }

    private Op next(State s, int t) {
        int pc = s.cursors.get(t).pc;
        var code = program.threads().get(t);
        return pc == code.size() ? Op.EXIT : code.get(pc);
    }

    private int blocker(State s, Op op) {
        return switch (op) {
            case A -> s.a;
            case B -> s.b;
            case JOIN -> joining(s, 1);
            case JOIN_HELPER -> joining(s, 2);
            default -> NONE;
        };
    }

    private int joining(State s, int target) {
        int pc = s.cursors.get(target).pc;
        if (pc == NONE) throw new AssertionError("Unexpected join before start");
        return pc == ENDED ? NONE : target;
    }

    record Move(int thread, String kind, int arg, String statement) {
        Move(int thread, String kind, int arg) { this(thread, kind, arg, ""); }
        boolean memory() { return kind.equals("READ") || kind.equals("WRITE"); }
    }

    private record Replay(State state, int matched) {}

    // The analyzer can slice unused memory events out of the prefix. Look for
    // a legal completion of precisely those gaps; every synchronization step
    // and every reported access must still match in the order given.
    boolean accepts(List<Move> prefix, List<Move> cycle) {
        if (cycle.isEmpty() || cycle.stream().map(Move::thread).distinct().count() != cycle.size()) return false;
        var reached = new HashSet<Replay>();
        var queue = new ArrayDeque<Replay>();
        queue.add(new Replay(initial(), 0));
        while (!queue.isEmpty()) {
            var here = queue.remove();
            if (!reached.add(here)) continue;
            var s = here.state;
            int i = here.matched;
            if (i == prefix.size() && ring(s, cycle)) return true;
            for (int t = 0; t < s.cursors.size(); t++) {
                if (s.cursors.get(t).pc < 0) continue;
                var op = next(s, t);
                if (blocker(s, op) != NONE) continue;
                var after = step(s, t, op);
                var move = observe(s, t, op, after);
                if (move == null || move.memory()) queue.add(new Replay(after, i));
                if (i < prefix.size() && prefix.get(i).equals(move)) queue.add(new Replay(after, i + 1));
            }
        }
        return false;
    }

    private boolean ring(State s, List<Move> cycle) {
        for (int i = 0; i < cycle.size(); i++) {
            var move = cycle.get(i);
            int t = move.thread;
            if (s.cursors.get(t).pc < 0) return false;
            var op = next(s, t);
            if (blocker(s, op) != cycle.get((i + 1) % cycle.size()).thread) return false;
            if (!move.equals(observe(s, t, op, s))) return false;
        }
        return true;
    }

    private Move observe(State s, int t, Op op, State after) {
        return switch (op) {
            case A, B -> new Move(t, "REQUIRE", op == Op.A ? 1 : 2);
            case UNLOCK_A, UNLOCK_B -> new Move(t, "RELEASE", op == Op.UNLOCK_A ? 1 : 2);
            case START, START_HELPER -> new Move(t, "CREATE", op == Op.START ? 1 : 2);
            case JOIN, JOIN_HELPER -> new Move(t, "JOIN", op == Op.JOIN ? 1 : 2);
            case EXIT -> new Move(t, "EXIT", 0);
            case WRITE, ZERO, SEED, INCREMENT -> new Move(t, "WRITE", after.data, op.source);
            case SET, CLEAR, SIGNAL -> new Move(t, "WRITE", after.ready ? 1 : 0, op.source);
            case IF_READY, IF_NOT_READY -> new Move(t, "READ", s.ready ? 1 : 0, op.source);
            case SNAPSHOT, IF_DATA, IF_OTHER, IF_ZERO, IF_ONE, IF_TWO -> new Move(t, "READ", s.data, op.source);
            case IF_RISE -> s.cursors.get(t).saved == 73 ? null : new Move(t, "READ", s.data, op.source);
            case IF_FALL -> s.cursors.get(t).saved != 73 ? null : new Move(t, "READ", s.data, op.source);
            case IF_SAVED, IF_INPUT, END_IF -> null;
        };
    }

    private State step(State s, int t, Op op) {
        var cursors = new ArrayList<>(s.cursors);
        int next = cursors.get(t).pc + 1;
        int saved = cursors.get(t).saved;
        int a = s.a, b = s.b, data = s.data;
        boolean ready = s.ready;
        switch (op) {
            case START, START_HELPER -> {
                int target = op == Op.START ? 1 : 2;
                if (cursors.set(target, new Cursor(0, 0)).pc != NONE) throw new AssertionError("Repeated start");
            }
            case JOIN, JOIN_HELPER, END_IF -> {}
            case EXIT -> next = ENDED;
            case A -> a = t;
            case B -> b = t;
            case UNLOCK_A -> {
                if (a != t) throw new AssertionError("Unlock A without ownership");
                a = NONE;
            }
            case UNLOCK_B -> {
                if (b != t) throw new AssertionError("Unlock B without ownership");
                b = NONE;
            }
            case WRITE -> data = input;
            case ZERO -> data = 0;
            case SEED -> data = 73;
            case SET -> ready = true;
            case CLEAR -> ready = false;
            case SIGNAL -> ready = input == 73;
            case SNAPSHOT -> saved = data;
            case INCREMENT -> data = saved + 1;
            default -> {
                boolean taken = switch (op) {
                    case IF_INPUT -> input == 73;
                    case IF_DATA -> data == 73;
                    case IF_OTHER -> data != 73;
                    case IF_SAVED -> saved == 73;
                    case IF_READY -> ready;
                    case IF_NOT_READY -> !ready;
                    case IF_RISE -> saved != 73 && data == 73;
                    case IF_FALL -> saved == 73 && data != 73;
                    case IF_ZERO -> data == 0;
                    case IF_ONE -> data == 1;
                    case IF_TWO -> data == 2;
                    default -> throw new AssertionError(op);
                };
                // The generated templates permit monitors inside guards but no nested guards.
                if (!taken) {
                    var code = program.threads().get(t);
                    while (code.get(next++) != Op.END_IF) {
                        if (code.get(next - 1).name().startsWith("IF_")) throw new AssertionError("Nested guard");
                    }
                }
            }
        }
        cursors.set(t, new Cursor(next, saved));
        return new State(List.copyOf(cursors), a, b, data, ready);
    }
}
