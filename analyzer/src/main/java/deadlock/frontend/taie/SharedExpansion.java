package deadlock.frontend.taie;

import deadlock.model.Bounds;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.SharedGraph;
import deadlock.model.SourceSite;
import pascal.taie.World;
import pascal.taie.analysis.graph.cfg.CFGEdge;
import pascal.taie.ir.exp.NewArray;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.*;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.classes.Modifier;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.ReferenceType;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static deadlock.frontend.taie.JavaHeap.*;
import static deadlock.model.Event.Kind.*;
import static deadlock.model.Expr.*;
import static deadlock.model.Expr.Op.*;

/**
 * Compile bounded Java control flow into one guarded graph, without a seed
 * model, a thread interleaving, or a Cartesian product of thread paths.
 * Only the optional shared pass uses this compiler. Dispatch, monitor depth,
 * object identities and supported JDK calls use the ordinary Java semantics.
 */
final class SharedExpansion extends JavaExpansion {
    private final Program.ExpansionCheck check;
    private final boolean foldInitial;
    private final ReferenceChoices references;
    // Only the signatures of potentially modified references survive a
    // restart. Object identities and read slots belong to exactly one graph.
    private final Set<String> mutable;
    private final Set<String> assumedStable = new HashSet<>();
    private final Set<String> folded = new HashSet<>();
    private final Set<String> modified = new HashSet<>();
    private final Map<Integer, SharedGraph.Location> locations = new HashMap<>();
    private final Map<Integer, Ref> lateJoins = new HashMap<>();
    private int nextRead;
    private int merges;
    private int steps;

    SharedExpansion(Map<String, JMethod> methods, Bounds bounds, Program.ExpansionCheck check) {
        this(methods, bounds, check, true, new HashSet<>());
    }

    private SharedExpansion(Map<String, JMethod> methods, Bounds bounds, Program.ExpansionCheck check,
                            boolean foldInitial, Set<String> mutable) {
        super(methods, bounds, List.of());
        this.check = check;
        this.foldInitial = foldInitial;
        this.mutable = mutable;
        references = new ReferenceChoices(check);
    }

    SharedGraph compile(JMethod entry, JavaParameters parameters, Map<Integer, Integer> fixed) {
        var pass = this;
        while (true) {
            try {
                var graph = pass.expandAll(entry, parameters, fixed);
                // A store reached via a newly discovered receiver may disprove
                // an earlier snapshot. Never keep any part of such a graph.
                if (pass.assumedStable.stream().noneMatch(mutable::contains)) return graph;
                pass = new SharedExpansion(methods, bounds, check, pass.foldInitial, mutable);
            } catch (Invalidated ignored) {
                pass = new SharedExpansion(methods, bounds, check, false, mutable);
            }
        }
    }

    private SharedGraph expandAll(JMethod entry, JavaParameters parameters, Map<Integer, Integer> fixed) {
        nextRead = parameters.inputs().size();
        var args = parameters.arguments(heap, entry, fixed);
        var main = heap.allocate(World.get().getTypeSystem().getClassType("java.lang.Thread"), 0);
        tasks.add(new GuardedTask(null, main, new Target(entry, null, args), new SharedHeap()));
        int expanded = 0;
        do {
            while (expanded < tasks.size()) tasks.get(expanded++).expand();
        } while (references.advance());
        var descriptions = tasks.stream().map(t -> new EventGraph.ThreadInstance(t.tid, t.parent,
                t.target == null ? "<java.lang.Thread: void run()>" : t.target.method().getSignature(),
                List.of())).toList();
        var graph = new EventGraph(parameters.inputs(), events, tasks.size(), descriptions, true);
        var targets = new HashMap<Integer, List<Integer>>();
        lateJoins.forEach((key, receiver) -> targets.put(key, tasks.stream()
                .filter(t -> t.thread == receiver).map(t -> t.tid).toList()));
        return new SharedGraph(graph, nextRead - parameters.inputs().size(), locations, targets, 0, merges);
    }

    private record Context(int iterations, Map<Integer, Integer> holds, Map<Ref, Integer> handles,
                           SharedHeap memory, Set<String> initialized) {}

    private record Arm(Expr guard, Context state, Object value, SourceSite site) {}
    private record Pending(JavaFrame frame, Expr guard, Context state) {}
    private record Position(int iterations, int waitIterations, int index, int entries) {}

    private static final class Invalidated extends RuntimeException {
        Invalidated() { super(null, null, false, false); }
    }

    /** A suspended invoke, with the monitor acquired at synchronized entry. */
    private record Caller(JavaFrame frame, Ref implicit, Caller outer) {
        Caller freeze() {
            return new Caller(new JavaFrame(frame), implicit, outer == null ? null : outer.freeze());
        }
    }

    /** Non-scalar return alternatives resume the caller with separate continuations. */
    private static final class Alternatives extends RuntimeException {
        final List<Arm> arms;
        Alternatives(List<Arm> arms) {
            super(null, null, false, false);
            this.arms = arms;
        }
    }

    private static Expr union(Expr a, Expr b) {
        if (a.op() == LAND && b.op() == LAND && a.args().get(0) == b.args().get(0)
                && or(a.args().get(1), b.args().get(1)) == ONE) return a.args().get(0);
        return or(a, b);
    }

    private static Object merge(Expr pick, Object a, Object b) {
        if (a == b) return a;
        if (a instanceof Expr x && b instanceof Expr y) {
            if (x.op() == CONST && y.op() == CONST && x.value() == y.value()) return x;
            return of(ITE, pick, x, y);
        }
        throw new IllegalStateException("Incompatible merge");
    }

    private static boolean compatible(Object a, Object b) {
        return a == b || (a instanceof Expr && b instanceof Expr);
    }

    private final class GuardedTask extends Task {
        private SharedHeap memory;
        private Caller caller;
        private final int ancestorIterations;
        private BitSet after;
        private final Set<String> atBirth;
        private Expr guard = ONE;

        GuardedTask(GuardedTask parent, Ref thread, Target target, SharedHeap memory) {
            super(parent, thread, target);
            this.memory = memory;
            // Every execution reaching this task has already paid for all
            // loop entries on its chain of successful starts.
            ancestorIterations = parent == null ? 0 : parent.ancestorIterations + parent.iterations;
            after = parent == null ? new BitSet() : parent.after;
            atBirth = Set.copyOf(initialized);
        }

        private final JavaDecisions conditions = new JavaDecisions(List.of()) {
            @Override void require(Expr condition, String reason) {
                if (condition == ONE) return;
                if (condition == ZERO) throw unsupported(reason);
                cut(and(GuardedTask.this.guard, not(condition)), true, reason);
                GuardedTask.this.guard = and(GuardedTask.this.guard, condition);
                if (GuardedTask.this.guard == ZERO) throw new Truncated();
            }

            @Override boolean test(Expr predicate) {
                if (predicate.op() != CONST) throw unsupported("unhandled symbolic choice");
                return predicate.value() != 0;
            }
        };

        private Context snapshot() {
            return new Context(iterations, Map.copyOf(holds), Map.copyOf(handles),
                    memory, Set.copyOf(initialized));
        }

        private void restore(Context state, Expr path) {
            iterations = state.iterations;
            holds.clear();
            holds.putAll(state.holds);
            handles.clear();
            handles.putAll(state.handles);
            memory = state.memory;
            initialized.clear();
            initialized.addAll(state.initialized);
            guard = path;
        }

        @Override void expand() {
            initialized.clear();
            initialized.addAll(atBirth);
            site = new SourceSite(target == null ? "<java.lang.Thread: void run()>" : target.method().getSignature(),
                    -1, -1, List.of(), 0);
            try {
                if (tid == 0 && !target.args().isEmpty() && target.args().get(0) instanceof Ref args
                        && args.commandLine) {
                    for (var arg : args.initialArguments()) {
                        guard = of(LT, arg.index(), args.length);
                        writeReference("array#" + args.id, arg.index(), arg.value());
                    }
                    guard = ONE;
                }
                if (target == null) emit(EXIT, 0);
                else for (var arm : visit(target, List.of())) {
                    site = arm.site;
                    guard = arm.guard;
                    emit(EXIT, 0);
                }
            } catch (UnsupportedOperationException e) {
                cut(guard, true, e.getMessage());
            } catch (Truncated ignored) {
                // The reason was already emitted at the precise call or loop boundary.
            }
        }

        @Override void emit(Event.Kind kind, int arg) {
            events.add(new Event(events.size(), tid, kind, site, guard, constant(arg), false, ""));
        }

        private void cut(Expr at, boolean unknown, String reason) {
            if (at != ZERO) events.add(new Event(events.size(), tid, CUT, site, at, ZERO, unknown, reason));
        }

        @Override void truncate(String reason) {
            cut(guard, false, reason);
            throw new Truncated();
        }

        @Override void enterLoop() {
            if (iterations >= bounds.maxIterations() - ancestorIterations) {
                truncate("MAX_TOTAL_LOOP_ITERATIONS");
            }
            super.enterLoop();
        }

        private void writeReference(String name, Expr index, Object value) {
            access(name, index, identity(value), true);
            references.store(name, index, tid, value);
        }

        private static Expr identity(Object value) {
            return value == Null.VALUE ? ZERO : constant(ref(value).id);
        }

        private Expr access(String location, Expr index, Expr value) {
            return access(location, index, value, false);
        }

        private Expr access(String location, Expr index, Expr value, boolean reference) {
            int id = events.size();
            boolean read = value == null;
            if (read) value = input(nextRead++);
            locations.put(id, new SharedGraph.Location(location, index, reference));
            events.add(new Event(id, tid, read ? READ : WRITE, site, guard, value, false, ""));
            return value;
        }

        @Override boolean parallel() { return tid != 0 || handles.size() > 1; }
        @Override List<Integer> initializerContext() { return site.calls(); }

        @Override boolean monitorCall(Ref receiver, String signature, List<Object> args) {
            var kind = switch (signature) {
                case "void wait()", "void wait(long)", "void wait(long,int)" -> WAIT;
                case "void notify()" -> NOTIFY;
                case "void notifyAll()" -> NOTIFY_ALL;
                default -> null;
            };
            if (kind == null) return false;
            if (receiver == null || holds.getOrDefault(receiver.id, 0) <= 0) {
                throw unsupported(signature + " without owning its monitor");
            }
            if (!args.isEmpty() && !args.get(0).equals(0L)) throw unsupported("timed Object.wait");
            if (args.size() == 2) conditions.require(of(EQ, integer(args.get(1)), ZERO), "timed Object.wait");
            emit(kind, receiver.id);
            // WAIT atomically registers and drops *all* recursive claims.
            // Only the return path continues here, with the original depth.
            // No other lock changes. The solver may stop between the pair.
            if (kind == WAIT) emit(REACQUIRE, receiver.id);
            return true;
        }

        @Override void join(Ref receiver) {
            if (handles.containsKey(receiver) || receiver.creator == tid) {
                super.join(receiver);
            } else {
                // A sibling may be started AFTER this task's birth. Resolve
                // its identity against the selected CREATE at join time.
                lateJoins.put(-receiver.id, receiver);
                emit(JOIN, -receiver.id);
            }
        }

        @Override void bind(Ref t, Ref work) { memory = memory.bind(t, work); }
        @Override Ref runnable(Ref t) {
            if (t.creator != tid && !memory.published.contains(t)) {
                throw unsupported("uncertain Thread target lifetime");
            }
            return memory.runnables.get(t);
        }

        @Override void start(Ref child) {
            if (initializing) throw unsupported("start during class initialization");
            if (child.creator != tid || handles.containsKey(child)) throw unsupported("repeated or cross-thread start");
            if (depth >= bounds.maxThreadDepth()) truncate("MAX_THREAD_DEPTH");
            // Mutually exclusive CREATEs should not consume each other's budget.
            // The solver enforces the global bound over the completed prefix.
            if (handles.size() >= bounds.maxThreads()) throw unsupported("MAX_THREADS");
            if (tasks.size() >= Math.max(256, bounds.maxThreads())) throw unsupported("thread expansion limit");
            var work = worker(child);
            memory = memory.publish(tid, child, true);
            var task = new GuardedTask(this, child, work, memory);
            handles.put(child, task.tid);
            tasks.add(task);
            emit(CREATE, task.tid);
        }

        @Override Object execute(Target target, List<Integer> calls) {
            Expr incoming = guard;
            var ends = visit(target, calls);
            if (ends.isEmpty()) throw new Truncated();
            if (ends.size() > 1) {
                if (initializing) {
                    guard = incoming;
                    throw unsupported("divergent class initialization");
                }
                throw new Alternatives(ends);
            }
            var end = ends.get(0);
            restore(end.state, end.guard);
            site = end.site;
            return end.value;
        }

        private List<Arm> visit(Target target, List<Integer> calls) {
            var method = methods.get(target.method().getSignature());
            if (method == null || method.isAbstract() || method.isNative()) {
                throw unsupported("Java call " + target.method());
            }
            if (calls.size() > bounds.maxCallDepth()) truncate("MAX_CALL_DEPTH");
            if (method.isStatic()) initialize(method.getDeclaringClass());
            var body = code.computeIfAbsent(method.getSignature(), k -> JavaFrame.Code.of(method));
            var frame = new JavaFrame(body, target, calls, conditions);
            Ref implicit = null;
            if (Modifier.hasSynchronized(method.getModifiers())) {
                site = frame.site(iterations);
                implicit = method.isStatic() ? heap.classObject(method.getDeclaringClass().getType()) : ref(target.receiver());
                monitor(implicit, true);
            }
            return new Flow(implicit).run(frame);
        }

        /** Work list local to this invocation. Non-mergeable heaps/refs remain disjoint. */
        private final class Flow {
            private final TreeMap<Position, List<Pending>> todo = new TreeMap<>(Comparator
                    .comparingInt(Position::iterations).thenComparingInt(Position::index)
                    .thenComparingInt(Position::waitIterations)
                    .thenComparingInt(Position::entries));
            private final List<Arm> ends = new ArrayList<>();
            private final Ref implicit;

            Flow(Ref implicit) { this.implicit = implicit; }

            private void enqueue(JavaFrame frame, Expr path) {
                if (path == ZERO) return;
                var at = new Position(iterations, frame.waitIterations, frame.stmt.getIndex(), frame.entries());
                var waiting = todo.computeIfAbsent(at, k -> new ArrayList<>());
                var state = snapshot();
                for (int i = 0; i < waiting.size(); i++) {
                    var p = waiting.get(i);
                    if (!p.state.equals(state)) continue;
                    var old = p.frame.locals;
                    var next = frame.locals;
                    if (old.entrySet().stream().anyMatch(e -> next.containsKey(e.getKey())
                            && !compatible(e.getValue(), next.get(e.getKey())))) continue;
                    // Bindings defined on just one edge cannot be used at a Java
                    // definite-assignment join. Drop them instead of inventing values.
                    old.keySet().retainAll(next.keySet());
                    old.replaceAll((k, v) -> merge(path, next.get(k), v));
                    waiting.set(i, new Pending(p.frame, union(p.guard, path), state));
                    merges++;
                    return;
                }
                waiting.add(new Pending(frame, path, state));
            }

            private void finish(Object result) {
                var state = snapshot();
                for (int i = 0; i < ends.size(); i++) {
                    var p = ends.get(i);
                    if (p.state.equals(state) && compatible(p.value, result) && (site.calls().size() > 0 || p.site.equals(site))) {
                        ends.set(i, new Arm(union(p.guard, guard), state, merge(guard, result, p.value), site));
                        merges++;
                        return;
                    }
                }
                ends.add(new Arm(guard, state, result, site));
            }

            List<Arm> run(JavaFrame first) {
                enqueue(first, guard);
                return drain();
            }

            List<Arm> drain() {
                while (!todo.isEmpty()) {
                    var batch = todo.pollFirstEntry();
                    for (var p : batch.getValue()) {
                        restore(p.state, p.guard);
                        var frame = p.frame;
                        int entries = batch.getKey().entries;
                        try {
                            while (true) {
                                check.run();
                                if (++steps > 200_000) throw new IllegalStateException("Shared Java instruction limit");
                                site = frame.site(iterations);
                                if (entries == 1 && frame.code.loops().waitBody(frame.stmt)) {
                                    if (frame.waitIterations == check.waitDepth()) {
                                        // Reachability of this point is a separate SMT
                                        // query. It cannot serve as a blocked thread.
                                        cut(guard, true, Event.WAIT_DEPTH);
                                        throw new Truncated();
                                    }
                                    frame.waitIterations++;
                                } else for (int i = entries; i > 0; i--) enterLoop();
                                if (!step(frame)) break;
                                // Only one continuation and no pending predecessor
                                // that could merge with it. Keep the current state
                                // instead of copying it into and out of the queue.
                                if (batch.getValue().size() > 1 || !todo.isEmpty()) {
                                    enqueue(frame, guard);
                                    break;
                                }
                                entries = frame.entries();
                            }
                        } catch (Truncated ignored) {
                            // Keep already compiled prefixes of this branch.
                        } catch (UnsupportedOperationException e) {
                            cut(guard, true, e.getMessage());
                        }
                    }
                }
                return ends;
            }

            private void fork(JavaFrame frame, Stmt destination, Expr path) {
                if (path == ZERO) return;
                var next = new JavaFrame(frame);
                next.jump(destination);
                enqueue(next, path);
            }

            /** True when the current frame is the sole successor of this instruction. */
            private boolean step(JavaFrame frame) {
                var stmt = frame.stmt;
                if (stmt instanceof Return ret) {
                    if (implicit != null) monitor(implicit, false);
                    finish(ret.getValue() == null ? null : frame.value(ret.getValue()));
                    return false;
                }
                if (stmt instanceof If test) {
                    Expr c = frame.binary(test.getCondition());
                    for (var edge : frame.code.cfg().getOutEdgesOf(stmt)) {
                        boolean yes = edge.getKind() == CFGEdge.Kind.IF_TRUE;
                        fork(frame, edge.target(), and(guard, yes ? c : not(c)));
                    }
                    return false;
                }
                if (stmt instanceof SwitchStmt select) {
                    var key = integer(frame.value(select.getVar()));
                    var other = guard;
                    for (var choice : select.getCaseTargets()) {
                        Expr test = of(EQ, key, constant(choice.first()));
                        fork(frame, choice.second(), and(guard, test));
                        other = and(other, not(test));
                    }
                    fork(frame, select.getDefaultTarget(), other);
                    return false;
                }
                if (stmt instanceof Monitor m) {
                    monitor(ref(frame.value(m.getObjectRef())), m.isEnter());
                } else if (stmt instanceof InstanceOf test) {
                    var exp = test.getRValue();
                    var value = frame.value(exp.getValue());
                    boolean matches = value != Null.VALUE && World.get().getTypeSystem()
                            .isSubtype(exp.getCheckedType(), ref(value).type);
                    frame.locals.put(test.getLValue(), matches ? ONE : ZERO);
                } else if (stmt instanceof New n) {
                    if (n.getRValue() instanceof NewArray a) {
                        var length = integer(frame.value(a.getLength()));
                        conditions.require(of(GE, length, ZERO), "negative array size");
                        frame.locals.put(n.getLValue(), heap.array(a.getType(), length, tid));
                    } else frame.locals.put(n.getLValue(), allocate(frame, n));
                    references.allocated(ref(frame.value(n.getLValue())), after);
                } else if (stmt instanceof LoadField read) {
                    if (!loadField(frame, read)) return false;
                } else if (stmt instanceof StoreField write) {
                    storeField(frame, write);
                } else if (stmt instanceof LoadArray read) {
                    loadArray(frame, read);
                    return false;
                } else if (stmt instanceof StoreArray write) {
                    storeArray(frame, write);
                } else if (stmt instanceof Invoke call) {
                    SourceSite callSite = site;
                    caller = new Caller(frame, implicit, caller);
                    try {
                        Object result = invoke(frame, call);
                        if (call.isDynamic() && result instanceof Ref fresh) references.allocated(fresh, after);
                        site = callSite;
                        bindResult(frame, call, result);
                    } catch (Alternatives branches) {
                        site = callSite;
                        returns(frame, branches.arms);
                        return false;
                    } finally {
                        caller = caller.outer;
                    }
                } else frame.local(heap);
                frame.advance();
                return guard != ZERO;
            }

            private void returns(JavaFrame frame, List<Arm> arms) {
                var call = (Invoke) frame.stmt;
                for (var arm : arms) {
                    restore(arm.state, arm.guard);
                    if (call.isDynamic()) {
                        cut(guard, true, "branching callback in string concatenation");
                        continue;
                    }
                    var next = new JavaFrame(frame);
                    bindResult(next, call, arm.value);
                    next.advance();
                    enqueue(next, guard);
                }
            }

            private void bindResult(JavaFrame frame, Invoke call, Object value) {
                if (call.getResult() != null) {
                    if (value == null) throw unsupported("missing result of " + call);
                    frame.locals.put(call.getResult(), value);
                }
            }

            // Reference reads suspend the current path. Each alternative is
            // resumed with a concrete receiver under slot == object number.
            // All callers are frozen: another worker may supply an object
            // after this invocation has already returned on a different arm.
            private void suspend(JavaFrame frame, Var destination, String name, Expr index, boolean initialNull) {
                var slot = access(name, index, null, true);
                var saved = new Pending(new JavaFrame(frame), guard, snapshot());
                var parents = caller == null ? null : caller.freeze();
                var monitor = implicit;
                var prior = after;
                references.load(name, index, tid, slot.value(), initialNull, value -> {
                    after = references.prerequisites(prior, slot.value(), value);
                    restore(saved.state, and(saved.guard, of(EQ, slot, identity(value))));
                    var next = new JavaFrame(saved.frame);
                    next.locals.put(destination, value);
                    next.advance();
                    caller = parents;
                    try {
                        var arms = new Flow(monitor).run(next);
                        while (caller != null && !arms.isEmpty()) {
                            var call = caller;
                            caller = call.outer;
                            site = call.frame.site(iterations);
                            var continuation = new Flow(call.implicit);
                            continuation.returns(call.frame, arms);
                            arms = continuation.drain();
                        }
                        for (var arm : arms) {
                            site = arm.site;
                            guard = arm.guard;
                            emit(EXIT, 0);
                        }
                    } finally {
                        caller = null;
                    }
                });
            }

            // A direct snapshot is safe only when the object was reachable
            // at start or local publication, and no concurrent store changes
            // the field. An object received from another worker may have
            // entirely different constructor writes; always read its events.
            private boolean stable(Ref owner, String key, boolean isStatic) {
                if (mutable.contains(key) || !isStatic && !memory.published.contains(owner)) return false;
                assumedStable.add(key);
                return true;
            }

            private boolean loadField(JavaFrame frame, LoadField read) {
                var access = read.getFieldAccess();
                var field = access.getFieldRef().resolve();
                Object result;
                if (field.getDeclaringClass().getName().equals("java.lang.System")
                        && (field.getName().equals("out") || field.getName().equals("err"))) {
                    result = heap.stream(field.getName());
                } else {
                    var owner = base(frame, access);
                    String key = field.getSignature();
                    var cell = new SharedHeap.Field(owner, key);
                    var initial = memory.fields.get(cell);
                    boolean shared = field.isStatic() ? parallel() : memory.shared(tid, owner);
                    if (field.isStatic() && SharedHeap.scalar(field.getType().getName())) {
                        if (foldInitial && !initializing && !modified.contains(key) && initial instanceof Expr v) {
                            if (parallel()) folded.add(key);
                            result = v;
                        } else result = access(key, null, null);
                    } else if (shared && SharedHeap.scalar(field.getType().getName())) {
                        // As for reference fields, a published constructor value is
                        // provisional. A shared store anywhere invalidates the entire
                        // pass, including choices already made using this value.
                        result = initial instanceof Expr v && stable(owner, key, false)
                                ? v : access(key + "#" + owner.id, null, null);
                    } else if (shared && field.getType() instanceof ReferenceType
                            && !stable(owner, key, field.isStatic())) {
                        suspend(frame, read.getLValue(), field.isStatic() ? key : key + "#" + owner.id,
                                null, !(initial instanceof Ref));
                        return false;
                    } else {
                        if (shared && !field.isStatic() && !memory.published.contains(owner)) {
                            throw unsupported("unavailable constructor value " + key);
                        }
                        result = initial == null ? defaultValue(field.getType()) : initial;
                    }
                }
                frame.locals.put(read.getLValue(), result);
                return true;
            }

            private void storeField(JavaFrame frame, StoreField write) {
                var access = write.getFieldAccess();
                var field = access.getFieldRef().resolve();
                var owner = base(frame, access);
                String key = field.getSignature();
                var cell = new SharedHeap.Field(owner, key);
                Object value = frame.value(write.getRValue());
                boolean shared = field.isStatic() ? parallel() : memory.shared(tid, owner);
                String address = field.isStatic() ? key : key + "#" + owner.id;
                if (SharedHeap.scalar(field.getType().getName())) {
                    var stored = integer(JavaFrame.checked(field.getType(), value));
                    if (field.isStatic()) {
                        if (foldInitial) {
                            if (initializing || (!parallel() && memory.fields.containsKey(cell))) {
                                memory = memory.put(cell, stored, true);
                            } else if (parallel()) {
                                if (folded.contains(key)) throw new Invalidated();
                                modified.add(key);
                            }
                        }
                    } else if (!shared) memory = memory.put(cell, stored, false);
                    else mutable.add(key);
                    // Keep constructor writes at their actual program point.
                    // The backward slice removes all unobserved private stores.
                    access(address, null, stored);
                    return;
                }
                if (field.getType() instanceof ReferenceType) {
                    writeReference(address, null, value);
                    if (shared) {
                        mutable.add(key);
                        if (value instanceof Ref r) memory = memory.publish(tid, r, false);
                        return;
                    }
                } else if (shared) throw unsupported("shared wide field store " + key);
                memory = memory.put(cell, value, field.isStatic());
            }

            private void storeArray(JavaFrame frame, StoreArray store) {
                var access = store.getArrayAccess();
                var array = ref(frame.value(access.getBase()));
                Expr index = integer(frame.value(access.getIndex()));
                array.checkIndex(index, conditions);
                var type = ((ArrayType) array.type).elementType();
                Object value = JavaFrame.checked(type, frame.value(store.getRValue()));
                boolean shared = memory.shared(tid, array);
                String name = "array#" + array.id;
                if (type instanceof ReferenceType) {
                    writeReference(name, index, value);
                    if (shared) {
                        mutable.add(array.type.getName());
                        if (value instanceof Ref r) memory = memory.publish(tid, r, false);
                        return;
                    }
                } else {
                    access(name, index, integer(value));
                    if (shared || memory.globals.contains(array)) return;
                }
                memory = memory.store(array, index, value);
            }

            private void loadArray(JavaFrame frame, LoadArray load) {
                var access = load.getArrayAccess();
                var array = ref(frame.value(access.getBase()));
                Expr index = integer(frame.value(access.getIndex()));
                array.checkIndex(index, conditions);
                var type = ((ArrayType) array.type).elementType();
                boolean shared = memory.shared(tid, array);
                if (SharedHeap.scalar(type.getName()) && (shared || memory.globals.contains(array))) {
                    frame.locals.put(load.getLValue(), access("array#" + array.id, index, null));
                    frame.advance();
                    enqueue(frame, guard);
                    return;
                }
                if (type instanceof ReferenceType && shared && !stable(array, array.type.getName(), false)) {
                    if (array.commandLine) {
                        conditions.require(of(LT, index, constant(array.initialArguments().size())),
                                "unknown command-line slot; set arg-count");
                    }
                    suspend(frame, load.getLValue(), "array#" + array.id, index, !array.commandLine);
                    return;
                }
                // Private arrays, including arrays of locks, retain exact aliases.
                // A reference-valued load may lead to different lock identities.
                var entries = memory.elements.getOrDefault(array, List.of());
                if (SharedHeap.scalar(type.getName())) {
                    Expr value = ZERO;
                    for (var e : entries) value = of(ITE, of(EQ, index, e.index()), integer(e.value()), value);
                    frame.locals.put(load.getLValue(), value);
                    frame.advance();
                    enqueue(frame, guard);
                    return;
                }
                if (!(type instanceof ReferenceType)) throw unsupported("array of " + type);
                Expr pending = guard;
                for (int i = entries.size() - 1; i >= 0 && pending != ZERO; i--) {
                    var e = entries.get(i);
                    var match = of(EQ, index, e.index());
                    Expr branch = and(pending, match);
                    // Reference choices split lock identities and can duplicate
                    // an entire thread tree. Discard only proven infeasible arms.
                    if (branch != ZERO && (match.op() == CONST || check.possible(branch))) {
                        deliver(frame, load, branch, e.value());
                    }
                    pending = and(pending, not(match));
                }
                if (!array.commandLine) {
                    if (pending != ZERO && (index.op() == CONST || check.possible(pending))) {
                        deliver(frame, load, pending, Null.VALUE);
                    }
                }
                else {
                    for (var arg : array.initialArguments()) {
                        var match = of(EQ, index, arg.index());
                        deliver(frame, load, and(pending, match), arg.value());
                        pending = and(pending, not(match));
                    }
                    cut(pending, true, "unknown command-line slot; set arg-count");
                }
            }

            private void deliver(JavaFrame frame, LoadArray load, Expr at, Object value) {
                if (at == ZERO) return;
                var next = new JavaFrame(frame);
                next.locals.put(load.getLValue(), value);
                next.advance();
                enqueue(next, at);
            }
        }
    }
}
