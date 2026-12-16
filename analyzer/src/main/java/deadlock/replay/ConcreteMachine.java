package deadlock.replay;

import deadlock.model.Bounds;
import deadlock.model.Candidate.Step;
import deadlock.model.Event.Kind;
import deadlock.model.Program;
import deadlock.model.Program.Insn;
import deadlock.model.Program.Method;
import deadlock.model.SourceSite;
import deadlock.replay.WitnessChecker.Wait;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Executes Java int operations and local calls up to a synchronization boundary.
 * No symbolic guards, event graph, solver variables or inferred lock pairings are used.
 */
final class ConcreteMachine {
    private record Handle(int tid) {}
    private record Target(String method, List<Object> captures) {}

    private static final class Frame {
        final Frame caller;
        final Method method;
        final Map<Integer, Object> slots = new HashMap<>();
        final List<Integer> calls = new ArrayList<>();
        final BitSet visited = new BitSet();
        int pc;

        Frame(Frame caller, Method method, List<?> arguments) {
            this.caller = caller;
            this.method = method;
            if (caller != null) {
                calls.addAll(caller.calls);
                calls.add(caller.instruction().index());
            }
            if (method.params().size() != arguments.size()) {
                throw new IllegalArgumentException("Wrong argument count for " + method.signature());
            }
            for (int i = 0; i < arguments.size(); i++) {
                var param = method.params().get(i);
                Object value = arguments.get(i);
                if (param.bool() && !value.equals(0) && !value.equals(1)) {
                    throw new IllegalArgumentException("Invalid boolean argument " + param.name());
                }
                slots.put(param.slot(), value);
            }
        }

        Insn instruction() {
            if (pc < 0 || pc >= method.code().size()) {
                throw new IllegalArgumentException("Invalid pc " + pc + " in " + method.signature());
            }
            return method.code().get(pc);
        }

        List<Object> arguments() {
            return instruction().args().stream().map(slot -> {
                Object value = slots.get(slot);
                if (value == null) {
                    throw new IllegalArgumentException("Uninitialized slot " + slot);
                }
                return value;
            }).toList();
        }

        void advance(Object result) {
            Insn insn = instruction();
            if (insn.dst() >= 0) {
                if (result == null) {
                    throw new IllegalArgumentException("Missing value for slot " + insn.dst());
                }
                slots.put(insn.dst(), result);
            }
            pc = insn.next();
        }
    }

    private static final class Task {
        final int depth;
        Frame top;
        int iterations;

        Task(int depth, Frame root) {
            this.depth = depth;
            this.top = root;
        }

        SourceSite site() {
            Insn insn = top.instruction();
            return new SourceSite(top.method.signature(), insn.index(), insn.line(), top.calls, iterations);
        }
    }

    private final Program program;
    private final Bounds bounds;
    // Ended tasks retain their id and any unreleased locks.
    private final Map<Integer, Task> tasks = new HashMap<>();
    private final Map<Integer, Step> locks = new HashMap<>();
    private int iterations;

    ConcreteMachine(Program program, Bounds bounds, List<Integer> inputs) {
        this.program = program;
        this.bounds = bounds;
        tasks.put(0, new Task(0, frame(null, program.entry(), inputs)));
    }

    private Frame frame(Frame caller, String signature, List<?> args) {
        Method method = program.methods().get(signature);
        if (method == null) {
            throw new IllegalArgumentException("Missing body for " + signature);
        }
        return new Frame(caller, method, args);
    }

    int threadCount() {
        return tasks.size();
    }

    boolean alive(int tid) {
        return tasks.containsKey(tid) && tasks.get(tid).top != null;
    }

    /** Advance local computations only. A proposed child id is bound upon a successful CREATE. */
    Step next(int tid, int childId) {
        if (!alive(tid)) {
            throw new IllegalArgumentException("T" + tid + " has not been created or already exited");
        }
        Task task = tasks.get(tid);
        while (true) {
            Frame f = task.top;
            Insn insn = f.instruction();
            try {
                List<Object> args = f.arguments();
                Kind kind = switch (insn.op()) {
                    case REQUIRE -> Kind.REQUIRE;
                    case RELEASE -> Kind.RELEASE;
                    case JOIN -> Kind.JOIN;
                    case CREATE -> task.depth >= bounds.maxThreadDepth() || tasks.size() >= bounds.maxThreads()
                            ? Kind.CUT : Kind.CREATE;
                    case ITER -> iterations >= bounds.maxIterations() ? Kind.CUT : Kind.ITER;
                    case RETURN -> f.caller == null ? Kind.EXIT : null;
                    case CALL -> f.calls.size() >= bounds.maxCallDepth() ? Kind.CUT : null;
                    case UNSUPPORTED -> throw new IllegalArgumentException(insn.target());
                    default -> null;
                };
                if (kind != null) {
                    int arg = switch (kind) {
                        case REQUIRE, RELEASE -> integer(args.get(0));
                        case CREATE -> childId;
                        case JOIN -> {
                            if (!(args.get(0) instanceof Handle handle)) {
                                throw new IllegalArgumentException("Join without a creation handle");
                            }
                            yield handle.tid();
                        }
                        default -> 0;
                    };
                    return new Step(tid, kind, task.site(), arg);
                }

                // A normalized loop must cross an ITER boundary before revisiting a pc.
                if (f.visited.get(f.pc)) {
                    throw new IllegalArgumentException("Cycle without ITER");
                }
                f.visited.set(f.pc);
                switch (insn.op()) {
                    case GOTO -> f.pc = insn.next();
                    case IF_EQ, IF_NE, IF_LT, IF_LE, IF_GT, IF_GE ->
                            f.pc = branch(insn, args.get(0), args.get(1)) ? insn.jump() : insn.next();
                    case CALL -> task.top = frame(f, insn.target(), args);
                    case RETURN -> {
                        task.top = f.caller;
                        task.top.advance(args.isEmpty() ? null : args.get(0));
                    }
                    case REF -> f.advance(new Target(insn.target(), args));
                    default -> f.advance(evaluate(insn, args));
                }
            } catch (IllegalArgumentException | ArithmeticException e) {
                throw new IllegalArgumentException("T" + tid + " at " + task.site() + ": " + e.getMessage(), e);
            }
        }
    }

    void verify(Step proposed) {
        Step actual = next(proposed.tid(), proposed.arg());
        if (!actual.equals(proposed)) {
            throw new IllegalArgumentException("Expected " + actual + ", received " + proposed);
        }
    }

    Wait blocker(Step pending) {
        if (pending.kind() == Kind.REQUIRE) {
            Step held = locks.get(pending.arg());
            return held == null ? null : new Wait(pending, held.tid(), held);
        }
        if (pending.kind() == Kind.JOIN && alive(pending.arg())) {
            return new Wait(pending, pending.arg(), null);
        }
        return null;
    }

    void complete(Step step) {
        verify(step);
        if (step.kind() == Kind.CUT || blocker(step) != null) {
            throw new IllegalArgumentException("Cannot complete blocked or cut operation " + step);
        }
        Task task = tasks.get(step.tid());
        Frame f = task.top;
        Object result = null;
        int arg = step.arg();
        switch (step.kind()) {
            case REQUIRE -> locks.put(arg, step);
            case RELEASE -> {
                Step owner = locks.get(arg);
                if (owner == null || owner.tid() != step.tid()) {
                    throw new IllegalArgumentException("Release by non-owner at " + step);
                }
                locks.remove(arg);
            }
            case CREATE -> {
                List<Object> args = f.arguments();
                if (arg <= 0 || arg >= bounds.maxThreads() || tasks.containsKey(arg)
                        || !(args.get(0) instanceof Target target)) {
                    throw new IllegalArgumentException("Invalid child id or target at " + step);
                }
                var params = new ArrayList<>(target.captures());
                params.addAll(args.subList(1, args.size()));
                tasks.put(arg, new Task(task.depth + 1, frame(null, target.method(), params)));
                result = new Handle(arg);
            }
            case JOIN -> { /* A verified handle denotes an existing, now-ended task. */ }
            case ITER -> {
                ++iterations;
                ++task.iterations;
                f.visited.clear();
            }
            case EXIT -> {
                task.top = null;
                return;
            }
            case CUT -> throw new AssertionError();
        }
        f.advance(result);
    }

    private static int integer(Object value) {
        if (value instanceof Integer n) {
            return n;
        }
        throw new IllegalArgumentException("Expected int, got " + value);
    }

    private static boolean branch(Insn insn, Object left, Object right) {
        if (left instanceof Handle && right instanceof Handle) {
            return switch (insn.op()) {
                case IF_EQ -> left.equals(right);
                case IF_NE -> !left.equals(right);
                default -> throw new IllegalArgumentException("Ordered handle comparison");
            };
        }
        int x = integer(left), y = integer(right);
        return switch (insn.op()) {
            case IF_EQ -> x == y;
            case IF_NE -> x != y;
            case IF_LT -> x < y;
            case IF_LE -> x <= y;
            case IF_GT -> x > y;
            case IF_GE -> x >= y;
            default -> throw new IllegalArgumentException("Invalid branch " + insn.op());
        };
    }

    private static Object evaluate(Insn insn, List<Object> args) {
        if (insn.op() == Program.Op.CONST) return insn.value();
        if (insn.op() == Program.Op.COPY) return args.get(0);
        int x = integer(args.get(0));
        int y = args.size() > 1 ? integer(args.get(1)) : 0;
        return switch (insn.op()) {
            case ADD -> x + y;
            case SUB -> x - y;
            case MUL -> x * y;
            case DIV -> x / y;
            case REM -> x % y;
            case NEG -> -x;
            case AND -> x & y;
            case OR -> x | y;
            case XOR -> x ^ y;
            case SHL -> x << y;
            case SHR -> x >> y;
            case USHR -> x >>> y;
            case I2B -> (int) (byte) x;
            case I2C -> (int) (char) x;
            case I2S -> (int) (short) x;
            default -> throw new IllegalArgumentException("Invalid expression " + insn.op());
        };
    }
}
