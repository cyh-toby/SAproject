package deadlock.symbolic;

import deadlock.expand.BoundedExpander;
import deadlock.expand.SyncSlice;
import deadlock.model.Bounds;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.Program.Insn;
import deadlock.model.Program.Method;
import deadlock.model.SourceSite;
import deadlock.symbolic.Value.Closure;
import deadlock.symbolic.Value.Reference;
import deadlock.symbolic.Value.Scalar;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiPredicate;

import static deadlock.model.Event.Kind;
import static deadlock.model.Expr.*;
import static deadlock.model.Program.Op.DIV;
import static deadlock.model.Program.Op.REM;
import static deadlock.symbolic.Value.integer;

/** Symbolic execution in local topological order, without enumerating global schedules. */
public final class EventGraphBuilder {
    private final Program program;
    private final Bounds bounds;
    private final BoundedExpander expander = new BoundedExpander();
    private final Map<String, SyncSlice> slices = new HashMap<>();
    private final List<EventGraph.Input> inputs = new ArrayList<>();
    private final List<Event> events = new ArrayList<>();
    private final List<ThreadTask> tasks = new ArrayList<>();
    private final Map<Creation, List<Integer>> instances = new HashMap<>();
    private final BiPredicate<List<EventGraph.Input>, Expr> feasible;

    private record Creation(int parent, String method, List<Integer> calls, int index, String target) {}
    private record ThreadTask(int tid, int parent, int depth, Method entry, Expr guard, List<Value> args) {
        EventGraph.ThreadInstance describe() {
            var numbers = args.stream().map(v -> ((Scalar) v).number()).toList();
            return new EventGraph.ThreadInstance(tid, parent, entry.signature(), numbers);
        }
    }
    private record State(Expr guard, Map<Integer, Value> locals) {
        static State merge(State a, State b, SyncSlice slice, int pc) {
            var merged = new HashMap<Integer, Value>();
            a.locals.forEach((slot, v) -> {
                if (slice.needs(pc, slot) && b.locals.containsKey(slot)) {
                    merged.put(slot, Value.merge(a.guard, v, b.locals.get(slot)));
                }
            });
            return new State(or(a.guard, b.guard), merged);
        }
    }

    @FunctionalInterface
    private interface Continuation {
        void resume(int iterations, Expr guard, Value result);
    }

    public EventGraphBuilder(Program program, Bounds bounds) {
        this(program, bounds, null);
    }

    public EventGraphBuilder(Program program, Bounds bounds,
                             BiPredicate<List<EventGraph.Input>, Expr> feasible) {
        this.program = program;
        this.bounds = bounds;
        this.feasible = feasible;
    }

    public EventGraph build(Map<Integer, Integer> fixedInputs) {
        if (!tasks.isEmpty()) throw new IllegalStateException("Event graph already built");
        Method entry = program.methods().get(program.entry());
        if (entry == null) throw new IllegalArgumentException("No entry " + program.entry());
        var args = new ArrayList<Value>();
        for (var index : fixedInputs.keySet()) {
            if (index < 0 || index >= entry.params().size()) {
                throw new IllegalArgumentException("No input at position " + index);
            }
        }
        for (var p : entry.params()) {
            int index = inputs.size();
            Integer fixed = fixedInputs.get(index);
            if (p.bool() && fixed != null && fixed != 0 && fixed != 1) {
                throw new IllegalArgumentException("Expected 0 or 1 for boolean " + p.name());
            }
            inputs.add(new EventGraph.Input(p.name(), p.bool()));
            args.add(integer(fixed == null ? input(index) : constant(fixed)));
        }
        tasks.add(new ThreadTask(0, -1, 0, entry, ONE, args));
        for (int tid = 0; tid < tasks.size(); tid++) {
            var thread = tasks.get(tid);
            new Frame(thread, thread.entry, List.of(), null).run(0, thread.guard, thread.args);
        }
        return new EventGraph(inputs, events, tasks.size(), tasks.stream().map(ThreadTask::describe).toList());
    }

    private final class Frame {
        private final ThreadTask thread;
        private final Method method;
        private final SyncSlice slice;
        private final List<Integer> calls;
        private final Continuation caller;
        private final TreeMap<BoundedExpander.Point, State> pending = new TreeMap<>();

        private Frame(ThreadTask thread, Method method, List<Integer> calls, Continuation caller) {
            this.thread = thread;
            this.method = method;
            this.slice = slices.computeIfAbsent(method.signature(), k -> new SyncSlice(method));
            this.calls = calls;
            this.caller = caller;
        }

        private void run(int iterations, Expr guard, List<Value> args) {
            var env = new HashMap<Integer, Value>();
            for (int i = 0; i < args.size(); i++) env.put(method.params().get(i).slot(), args.get(i));
            enqueue(0, iterations, guard, env);
            while (!pending.isEmpty()) {
                var current = pending.pollFirstEntry();
                var point = current.getKey();
                new Transfer(method.code().get(point.pc()), point.iterations(), current.getValue()).apply();
            }
        }

        private void enqueue(int pc, int iterations, Expr guard, Map<Integer, Value> env) {
            if (guard == ZERO) return;
            pending.merge(expander.point(method, iterations, pc), new State(guard, env),
                    (a, b) -> State.merge(a, b, slice, pc));
        }

        /** A transfer can split off a guarded CUT while continuing the remaining inputs. */
        private final class Transfer {
            private final Insn insn;
            private final int iterations;
            private final Map<Integer, Value> env;
            private final SourceSite site;
            private Expr guard;

            private Transfer(Insn insn, int iterations, State state) {
                this.insn = insn;
                this.iterations = iterations;
                this.guard = state.guard;
                this.env = state.locals;
                this.site = new SourceSite(method.signature(), insn.index(), insn.line(), calls, iterations);
            }

            private void emit(Kind kind, Expr path, Expr arg, boolean unknown, String reason) {
                if (path != ZERO) {
                    events.add(new Event(events.size(), thread.tid, kind, site, path, arg, unknown, reason));
                }
            }

            private void cut(Expr path, boolean unknown, String reason) {
                emit(Kind.CUT, path, ZERO, unknown, reason);
            }

            private void require(Expr condition, String reason) {
                cut(and(guard, not(condition)), true, reason);
                guard = and(guard, condition);
            }

            private void resume(int count, Expr path, Value value) {
                if (path == ZERO) return;
                Map<Integer, Value> next = env;
                if (insn.dst() >= 0 && value != null && slice.needs(insn.next(), insn.dst())) {
                    next = new HashMap<>(env);
                    next.put(insn.dst(), value);
                }
                enqueue(insn.next(), count, path, next);
            }

            private void apply() {
                if (insn.op() == Program.Op.UNSUPPORTED) {
                    cut(guard, true, insn.target());
                    return;
                }
                var args = new ArrayList<Value>();
                for (int slot : insn.args()) {
                    Value arg = env.get(slot);
                    if (arg == null || arg == Value.Invalid.INSTANCE) {
                        cut(guard, true, "Undefined or incompatible local #" + slot);
                        return;
                    }
                    args.add(arg);
                }
                switch (insn.op()) {
                    case CONST -> resume(iterations, guard, integer(constant(insn.value())));
                    case COPY -> resume(iterations, guard, args.get(0));
                    case GOTO -> resume(iterations, guard, null);
                    case RETURN -> {
                        if (caller == null) emit(Kind.EXIT, guard, ZERO, false, "");
                        else caller.resume(iterations, guard, args.isEmpty() ? null : args.get(0));
                    }
                    case ITER -> {
                        if (iterations >= bounds.maxIterations()) {
                            cut(guard, false, "MAX_TOTAL_LOOP_ITERATIONS");
                        } else {
                            emit(Kind.ITER, guard, ZERO, false, "");
                            resume(iterations + 1, guard, null);
                        }
                    }
                    case CALL -> call(args);
                    case REF -> resume(iterations, guard,
                            new Reference(Map.of(insn.target(), new Closure(ONE, args))));
                    case CREATE -> create(args);
                    default -> scalar(args);
                }
            }

            private void call(List<Value> args) {
                Method callee = program.methods().get(insn.target());
                if (calls.size() >= bounds.maxCallDepth()) {
                    cut(guard, false, "MAX_CALL_DEPTH");
                } else if (callee == null || callee.params().size() != args.size()) {
                    cut(guard, true, "Unsupported call " + insn.target());
                } else {
                    var chain = new ArrayList<>(calls);
                    chain.add(insn.index());
                    new Frame(thread, callee, List.copyOf(chain), this::resume).run(iterations, guard, args);
                }
            }

            private void create(List<Value> args) {
                if (thread.depth >= bounds.maxThreadDepth()) {
                    cut(guard, false, "MAX_THREAD_DEPTH");
                    return;
                }
                if (!(args.get(0) instanceof Reference ref)) {
                    cut(guard, true, "Unresolved thread entry");
                    return;
                }
                for (var variant : ref.targets().entrySet()) {
                    Closure closure = variant.getValue();
                    Expr path = and(guard, closure.guard());
                    if (path == ZERO || (feasible != null && !feasible.test(inputs, path))) continue;
                    Method child = program.methods().get(variant.getKey());
                    var params = new ArrayList<>(closure.captures());
                    params.addAll(args.subList(1, args.size()));
                    if (child == null || child.params().size() != params.size()
                            || params.stream().anyMatch(v -> !(v instanceof Scalar))) {
                        cut(path, true, "Unsupported thread entry " + variant.getKey());
                    } else {
                        int tid = allocate(child, path, params);
                        if (tid < 0) {
                            cut(path, true, "MAX_THREADS");
                            continue;
                        }
                        emit(Kind.CREATE, path, constant(tid), false, "");
                        resume(iterations, path, new Scalar(constant(tid), ONE));
                    }
                }
            }

            private int allocate(Method child, Expr path, List<Value> params) {
                // Different loop exit counts can lead to the same later CREATE. Under
                // generation pressure reuse an instance only with a proof of exclusion.
                // All of its guards and arguments are complete before the child runs.
                List<Integer> ids = null;
                if (feasible != null) {
                    var key = new Creation(thread.tid, site.method(), calls, site.index(), child.signature());
                    ids = instances.computeIfAbsent(key, ignored -> new ArrayList<>());
                    for (int tid : ids) {
                        var other = tasks.get(tid);
                        if (feasible.test(inputs, and(other.guard, path))) continue;
                        var merged = new ArrayList<Value>();
                        for (int i = 0; i < params.size(); i++) {
                            merged.add(Value.merge(path, params.get(i), other.args.get(i)));
                        }
                        tasks.set(tid, new ThreadTask(tid, thread.tid, thread.depth + 1, child,
                                or(other.guard, path), merged));
                        return tid;
                    }
                }
                if (tasks.size() >= bounds.maxThreads()) return -1;
                int tid = tasks.size();
                tasks.add(new ThreadTask(tid, thread.tid, thread.depth + 1, child, path, params));
                if (ids != null) ids.add(tid);
                return tid;
            }

            private void scalar(List<Value> args) {
                if (args.stream().anyMatch(v -> !(v instanceof Scalar))) {
                    cut(guard, true, "Unexpected method reference in " + insn.op());
                    return;
                }
                Scalar a = (Scalar) args.get(0);
                Scalar b = args.size() > 1 ? (Scalar) args.get(1) : integer(ZERO);
                switch (insn.op()) {
                    case IF_EQ, IF_NE -> require(of(Op.EQ, a.isHandle(), b.isHandle()),
                            "Comparing a thread handle with an integer");
                    case JOIN -> require(a.isHandle(), "JOIN target lacks a creation handle");
                    default -> require(not(or(a.isHandle(), b.isHandle())),
                            "Thread handle used as an integer in " + insn.op());
                }
                if (guard == ZERO) return;
                switch (insn.op()) {
                    case REQUIRE, RELEASE, JOIN -> {
                        emit(Kind.valueOf(insn.op().name()), guard, a.number(), false, "");
                        resume(iterations, guard, null);
                    }
                    case IF_EQ, IF_NE, IF_LT, IF_LE, IF_GT, IF_GE -> {
                        Op comparison = Op.valueOf(insn.op().name().substring(3));
                        Expr test = of(comparison, a.number(), b.number());
                        enqueue(insn.jump(), iterations, and(guard, test), env);
                        enqueue(insn.next(), iterations, and(guard, not(test)), env);
                    }
                    default -> {
                        if (insn.op() == DIV || insn.op() == REM) {
                            require(of(Op.NE, b.number(), ZERO), "Possible integer division by zero");
                        }
                        Op op = Op.valueOf(insn.op().name());
                        Expr result = args.size() == 1 ? of(op, a.number()) : of(op, a.number(), b.number());
                        resume(iterations, guard, integer(result));
                    }
                }
            }
        }
    }
}
