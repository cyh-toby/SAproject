package deadlock.frontend.taie;

import deadlock.model.Bounds;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.SourceSite;
import deadlock.model.ThreadPaths;
import deadlock.model.PathEffects;
import pascal.taie.World;
import pascal.taie.ir.exp.FieldAccess;
import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.InvokeInstanceExp;
import pascal.taie.ir.exp.MethodHandle;
import pascal.taie.ir.exp.NewArray;
import pascal.taie.ir.exp.NewInstance;
import pascal.taie.ir.proginfo.MethodRef;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.LoadArray;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.Monitor;
import pascal.taie.ir.stmt.New;
import pascal.taie.ir.stmt.Return;
import pascal.taie.ir.stmt.StoreArray;
import pascal.taie.ir.stmt.StoreField;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.classes.Modifier;
import pascal.taie.language.classes.Subsignature;
import pascal.taie.language.type.ArrayType;
import pascal.taie.language.type.ClassType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static deadlock.frontend.taie.JavaHeap.*;
import static deadlock.model.Event.Kind.*;

/**
 * Expand one feasible set of Java paths. Local values are expressions over the
 * same inputs for all threads; their joint path predicate is solved with the schedule.
 * A path stops BEFORE an operation whose effect depends on an unmodelled value.
 */
class JavaExpansion {
    private static final String THREAD = "java.lang.Thread";
    private static final String OBJECT = "java.lang.Object";
    private static final String REENTRANT = "java.util.concurrent.locks.ReentrantLock";

    final Map<String, JMethod> methods;
    final Bounds bounds;
    private final JavaDecisions path;
    private LightMemory memory;
    final JavaHeap heap = new JavaHeap();
    final Map<String, JavaFrame.Code> code = new HashMap<>();
    final Set<String> initialized = new HashSet<>();
    final List<Event> events = new ArrayList<>();
    final List<Task> tasks = new ArrayList<>();
    private int instructions;
    private static final int INSTRUCTION_LIMIT = 200_000;
    private Task active;
    private boolean threadLimit;

    JavaExpansion(Map<String, JMethod> methods, Bounds bounds, List<Integer> seed) {
        this.methods = methods;
        this.bounds = bounds;
        this.path = new JavaDecisions(seed);
    }

    static boolean accepts(JMethod entry) {
        if (entry == null || !entry.isStatic() || entry.isNative() || entry.isAbstract()) return false;
        return switch (JavaEntry.classify(entry)) {
            case STANDARD_MAIN, LAB -> true;
            // A virtual call can hide all thread APIs from static entry discovery.
            case SCALAR_MAIN -> !usesSync(entry, new HashSet<>());
            default -> usesJava(entry, new HashSet<>());
        };
    }

    private static boolean usesSync(JMethod method, Set<String> visited) {
        if (!method.isApplication() || method.isNative() || method.isAbstract()
                || !visited.add(method.getSignature())) return false;
        return method.getIR().invokes(false).filter(Invoke::isStatic)
                .map(call -> call.getMethodRef().resolveNullable())
                .anyMatch(target -> target != null && (MethodLowering.isSyncPrimitive(target)
                        || usesSync(target, visited)));
    }

    private static boolean usesJava(JMethod method, Set<String> visited) {
        if (!method.isApplication() || method.isNative() || method.isAbstract()
                || !visited.add(method.getSignature())) return false;
        if (Modifier.hasSynchronized(method.getModifiers())) return true;
        for (var stmt : method.getIR()) {
            if (stmt instanceof Monitor) return true;
            if (stmt instanceof Invoke call && !call.isDynamic()) {
                var owner = call.getMethodRef().getDeclaringClass();
                if (owner.getName().equals(THREAD) || owner.getName().equals(REENTRANT)
                        || owner.getName().equals("java.util.concurrent.locks.Lock")) return true;
                if (owner.isApplication()) {
                    var target = call.getMethodRef().resolveNullable();
                    if (target != null && usesJava(target, visited)) return true;
                }
            }
        }
        return false;
    }

    Program.JavaPath build(JMethod method, JavaParameters parameters, Map<Integer, Integer> fixed,
                           ThreadPaths cache) {
        memory = new LightMemory(path, events);
        if (cache != null) {
            heap.context = cache.context();
            heap.site = () -> active == null ? null : active.site;
            if (cache.replaying()) cache = null;
        }
        var args = parameters.arguments(heap, method, fixed);
        var main = heap.allocate(World.get().getTypeSystem().getClassType(THREAD), 0);
        tasks.add(new Task(null, main, new Target(method, null, args)));
        var added = new ArrayList<ThreadPaths.Local>();
        var selected = new ArrayList<ThreadPaths.Local>();
        Expr joint = Expr.ONE;
        for (int i = 0; i < tasks.size(); i++) {
            active = tasks.get(i);
            int id = cache == null ? i : heap.context.thread(i);
            var cached = cache == null ? null : cache.lookup(id, path::matches);
            // Reconstruct launchers to recover captured expressions, start
            // snapshots and handles. Leaf hits include their full provenance.
            if (i != 0 && cached != null && !cached.launches()) {
                instructions += cached.instructions();
                selected.add(cached);
                joint = Expr.and(joint, cached.guard());
                continue;
            }
            int start = events.size(), cost = instructions;
            memory.enter(active);
            var effects = cache == null ? null : new PathEffects();
            if (effects != null) memory.record(heap.context, effects);
            active.expand();
            if (cache == null) continue;
            var own = path.takeGuard();
            var guard = Expr.and(active.birth, own);
            joint = Expr.and(joint, guard);
            if (cached == null) {
                int parent = i == 0 ? -1 : heap.context.thread(active.parent);
                var actions = events.subList(start, events.size()).stream()
                        .map(e -> new ThreadPaths.Action(e, heap.context)).toList();
                cached = new ThreadPaths.Local(id, parent, active.entry(), guard, own != Expr.ONE,
                        actions, instructions - cost, effects);
                added.add(cached);
            }
            selected.add(cached);
        }
        if (cache != null) {
            // The concrete cap depends on BFS creation order. A partial seed
            // must use the original expansion and its MAX_THREADS diagnostics.
            if (!threadLimit && instructions <= INSTRUCTION_LIMIT
                    && cache.append(parameters.inputs(), added, INSTRUCTION_LIMIT, bounds.maxThreads())) {
                return cache.compile(selected, joint);
            }
            if (cache.samples() > 0) return null;
        }
        var descriptions = tasks.stream().map(t -> new EventGraph.ThreadInstance(t.tid, t.parent,
                t.entry(), List.of())).toList();
        var traces = memory.validate();
        var graph = new EventGraph(parameters.inputs(), traces.validated(), tasks.size(), descriptions, true);
        var prefix = traces.beforeWrites() == null ? null
                : new EventGraph(parameters.inputs(), traces.beforeWrites(), tasks.size(), descriptions, true);
        return new Program.JavaPath(graph, Expr.and(joint, path.guard()), prefix);
    }

    private static boolean isThread(Ref object) {
        return World.get().getTypeSystem().isSubtype(World.get().getTypeSystem().getClassType(THREAD), object.type);
    }

    private static JMethod dispatch(Ref receiver, MethodRef ref) {
        var declared = ref.resolveNullable();
        if (declared == null) throw unsupported("unresolved method " + ref);
        // javac 17 also uses invokevirtual for calls to private methods.
        if (declared.isPrivate() || declared.isFinal()) return declared;
        var target = World.get().getClassHierarchy().dispatch(receiver.type, ref);
        if (target == null) throw unsupported("unresolved dispatch " + ref);
        if (!declared.isPublic() && !declared.isProtected() && target != declared
                && !packageName(declared).equals(packageName(target))) {
            throw unsupported("cross-package dispatch of " + ref);
        }
        return target;
    }

    private static String packageName(JMethod method) {
        String owner = method.getDeclaringClass().getName();
        return owner.substring(0, owner.lastIndexOf('.') + 1);
    }

    static final class Truncated extends RuntimeException {}

    class Task {
        final int tid = tasks.size();
        final int parent;
        final int depth;
        final Ref thread;
        final Target target;
        Expr birth = Expr.ONE;
        final Map<Ref, Integer> handles;
        final Map<Integer, Integer> holds = new HashMap<>();
        int iterations;
        boolean initializing;
        SourceSite site;

        Task(Task caller, Ref thread, Target target) {
            this.thread = thread;
            this.target = target;
            parent = caller == null ? -1 : caller.tid;
            depth = caller == null ? 0 : caller.depth + 1;
            handles = caller == null ? new HashMap<>() : new HashMap<>(caller.handles);
            handles.put(thread, tid);
        }

        String entry() {
            return target == null ? "<java.lang.Thread: void run()>" : target.method().getSignature();
        }

        void expand() {
            site = new SourceSite(target == null ? "<java.lang.Thread: void run()>" : target.method().getSignature(),
                    -1, -1, List.of(), 0);
            try {
                if (target != null) execute(target, List.of());
                emit(EXIT, 0);
            } catch (Truncated ignored) {
                // Stop at the configured bound, with no artificial thread exit.
            } catch (UnsupportedOperationException e) {
                events.add(new Event(events.size(), tid, CUT, site, Expr.ONE, Expr.ZERO, true, e.getMessage()));
            }
        }

        void emit(Event.Kind kind, int arg) {
            if (kind == JOIN) memory.join(arg);
            events.add(new Event(events.size(), tid, kind, site, Expr.ONE, Expr.constant(arg), false, ""));
        }

        void truncate(String reason) {
            events.add(new Event(events.size(), tid, CUT, site, Expr.ONE, Expr.ZERO, false, reason));
            throw new Truncated();
        }

        void enterLoop() {
            if (iterations >= bounds.maxIterations()) truncate("MAX_TOTAL_LOOP_ITERATIONS");
            emit(ITER, 0);
            iterations++;
        }

        private void lock(int id, boolean enter) {
            int count = holds.getOrDefault(id, 0);
            if (enter) {
                if (count == 0) emit(REQUIRE, id);
                holds.put(id, count + 1);
            } else {
                if (count == 0) throw unsupported("unlock without ownership");
                if (count == 1) emit(RELEASE, id);
                holds.put(id, count - 1);
            }
        }

        void monitor(Ref receiver, boolean enter) {
            // Thread.join uses the target's own monitor internally.
            if (isThread(receiver) || receiver.lambda != null || receiver.type.getName().equals("java.io.PrintStream")) {
                throw unsupported("unsupported monitor on " + receiver.type);
            }
            lock(receiver.id, enter);
        }

        boolean parallel() { return tasks.size() > 1; }

        void initialize(JClass owner) {
            if (!owner.isApplication() || !initialized.add(owner.getName())) return;
            var old = site;
            boolean nested = initializing;
            boolean success = false;
            try {
                if (owner.getSuperClass() != null) initialize(owner.getSuperClass());
                checkInterfaces(owner);
                var clinit = owner.getClinit();
                if (clinit != null) {
                    if (parallel()) throw unsupported("concurrent class initialization of " + owner);
                    initializing = true;
                    execute(new Target(clinit, null, List.of()), initializerContext());
                }
                success = true;
            } finally {
                if (!success) initialized.remove(owner.getName());
                else site = old;
                initializing = nested;
            }
        }

        private void checkInterfaces(JClass owner) {
            for (var iface : owner.getInterfaces()) {
                if (!iface.isApplication()) continue;
                if (iface.getClinit() != null) throw unsupported("interface initialization of " + iface);
                checkInterfaces(iface);
            }
        }

        Object execute(Target target, List<Integer> calls) {
            var method = methods.get(target.method().getSignature());
            if (method == null || method.isAbstract() || method.isNative()) {
                throw unsupported("Java call " + target.method());
            }
            if (calls.size() > bounds.maxCallDepth()) truncate("MAX_CALL_DEPTH");
            if (method.isStatic()) initialize(method.getDeclaringClass());
            var body = code.computeIfAbsent(method.getSignature(), k -> JavaFrame.Code.of(method));
            var frame = new JavaFrame(body, target, calls, path);
            var sync = Modifier.hasSynchronized(method.getModifiers());
            Ref implicit = null;
            if (sync) {
                site = frame.site(iterations);
                implicit = method.isStatic() ? heap.classObject(method.getDeclaringClass().getType()) : ref(target.receiver());
                monitor(implicit, true);
            }
            while (true) {
                site = frame.site(iterations);
                if (++instructions > INSTRUCTION_LIMIT) throw unsupported("Java expansion instruction limit");
                for (int i = frame.entries(); i > 0; i--) enterLoop();
                var stmt = frame.stmt;
                if (stmt instanceof Return ret) {
                    if (sync) monitor(implicit, false);
                    return ret.getValue() == null ? null : frame.value(ret.getValue());
                } else if (stmt instanceof Monitor m) {
                    monitor(ref(frame.value(m.getObjectRef())), m.isEnter());
                } else if (stmt instanceof New n) {
                    frame.locals.put(n.getLValue(), allocate(frame, n));
                } else if (stmt instanceof LoadField load) {
                    var access = load.getFieldAccess();
                    var field = access.getFieldRef().resolve();
                    if (field.getDeclaringClass().getName().equals("java.lang.System")
                            && (field.getName().equals("out") || field.getName().equals("err"))) {
                        frame.locals.put(load.getLValue(), heap.stream(field.getName()));
                    } else {
                        var obj = base(frame, access);
                        frame.locals.put(load.getLValue(), memory.read(obj, field.getSignature(), null, field.getType()));
                    }
                } else if (stmt instanceof StoreField store) {
                    var access = store.getFieldAccess();
                    var obj = base(frame, access);
                    memory.write(obj, access.getFieldRef().resolve().getSignature(), null, frame.value(store.getRValue()));
                } else if (stmt instanceof LoadArray load) {
                    var access = load.getArrayAccess();
                    var array = ref(frame.value(access.getBase()));
                    var index = integer(frame.value(access.getIndex()));
                    array.checkIndex(index, path);
                    var type = ((ArrayType) array.type).elementType();
                    frame.locals.put(load.getLValue(), memory.read(array, null, index, type));
                } else if (stmt instanceof StoreArray store) {
                    var access = store.getArrayAccess();
                    var array = ref(frame.value(access.getBase()));
                    var index = integer(frame.value(access.getIndex()));
                    array.checkIndex(index, path);
                    var type = ((ArrayType) array.type).elementType();
                    memory.write(array, null, index, frame.convert(type, store.getRValue()));
                } else if (stmt instanceof Invoke call) {
                    var old = site;
                    var result = invoke(frame, call);
                    site = old;
                    if (call.getResult() != null) {
                        if (result == null) throw unsupported("missing result of " + call);
                        frame.locals.put(call.getResult(), result);
                    }
                } else {
                    frame.local(heap);
                }
                frame.advance();
            }
        }

        List<Integer> initializerContext() { return List.of(); }

        void join(Ref receiver) {
            Integer id = handles.get(receiver);
            if (id != null) emit(JOIN, id);
            else if (receiver.creator != tid) throw unsupported("join with unknown start order");
            // A non-started thread allocated by the caller isn't alive.
        }

        Ref base(JavaFrame frame, FieldAccess access) {
            var field = access.getFieldRef().resolve();
            if (!field.isApplication()) throw unsupported("external field " + field);
            if (access instanceof InstanceFieldAccess instance) return ref(frame.value(instance.getBase()));
            initialize(field.getDeclaringClass());
            return heap.classObject(field.getDeclaringClass().getType());
        }

        Ref allocate(JavaFrame frame, New n) {
            if (n.getRValue() instanceof NewArray a) {
                var length = integer(frame.value(a.getLength()));
                path.require(Expr.of(Expr.Op.GE, length, Expr.ZERO), "negative array size");
                return heap.array(a.getType(), length, tid);
            }
            if (!(n.getRValue() instanceof NewInstance instance)) throw unsupported("multidimensional array");
            var k = instance.getType().getJClass();
            if (!k.isApplication() && !Set.of(THREAD, OBJECT, REENTRANT).contains(k.getName())) {
                throw unsupported("allocation of " + k.getName());
            }
            initialize(k);
            return heap.allocate(instance.getType(), tid);
        }

        // Only the shared frontend has a wait set and notification clocks.
        boolean monitorCall(Ref receiver, String signature, List<Object> args) {
            return false;
        }

        Object invoke(JavaFrame frame, Invoke invoke) {
            var exp = invoke.getInvokeExp();
            var args = exp.getArgs().stream().map(frame::value).toList();
            if (exp instanceof InvokeDynamic dynamic) {
                if (dynamic.getBootstrapMethodRef().getDeclaringClass().getName()
                        .equals("java.lang.invoke.StringConcatFactory")) {
                    for (var arg : args) format(arg);
                    return heap.allocate(dynamic.getType(), tid);
                }
                return lambda(dynamic, args);
            }
            Ref receiver = exp instanceof InvokeInstanceExp instance ? ref(frame.value(instance.getBase())) : null;
            var ref = invoke.getMethodRef();
            if (receiver != null && receiver.lambda != null && ref.getSubsignature().toString().equals("void run()")) {
                return call(receiver.lambda);
            }
            var method = invoke.isVirtual() || invoke.isInterface()
                    ? dispatch(receiver, ref) : ref.resolveNullable();
            if (method == null) throw unsupported("unresolved method " + ref);
            if (MethodLowering.isMarker(method)) {
                enterLoop();
                return null;
            }
            if (method.isApplication()) return call(new Target(method, receiver, args));
            String owner = method.getDeclaringClass().getName();
            String signature = method.getSubsignature().toString();
            if (owner.equals("java.lang.Integer") && signature.equals("int parseInt(java.lang.String)")) {
                var string = ref(args.get(0));
                if (string.decimal != null) return string.decimal;
                throw unsupported("parseInt needs a decimal command-line argument");
            }
            if (owner.equals(OBJECT) && signature.equals("void <init>()")) return null;
            if (owner.equals(OBJECT) && monitorCall(receiver, signature, args)) return null;
            if (owner.equals(THREAD)) {
                switch (signature) {
                    case "void <init>()" -> {}
                    case "void <init>(java.lang.String)" -> ref(args.get(0));
                    case "void <init>(java.lang.Runnable)", "void <init>(java.lang.Runnable,java.lang.String)" -> {
                        if (args.size() == 2) ref(args.get(1));
                        var work = LightMemory.use(args.get(0));
                        bind(receiver, work == Null.VALUE ? null : ref(work));
                    }
                    case "java.lang.Thread currentThread()" -> { return thread; }
                    case "void start()" -> start(receiver);
                    case "void join()", "void join(long)" -> {
                        if (!args.isEmpty() && !LightMemory.use(args.get(0)).equals(0L)) throw unsupported("timed join");
                        join(receiver);
                    }
                    case "void run()" -> {
                        if (runnable(receiver) != null) {
                            if (receiver.creator != tid || handles.containsKey(receiver)) {
                                throw unsupported("direct run with uncertain Thread target lifetime");
                            }
                            var work = worker(runnable(receiver));
                            if (work != null) call(work);
                        }
                    }
                    case "void sleep(long)" -> {
                        if (!(LightMemory.use(args.get(0)) instanceof Long ms) || ms < 0) throw unsupported("invalid sleep");
                    }
                    case "void yield()" -> {}
                    default -> throw unsupported("Thread API " + signature);
                }
                return null;
            }
            if (owner.equals(REENTRANT) && receiver != null && receiver.type.getName().equals(REENTRANT)) {
                // A ReentrantLock and its intrinsic monitor are distinct resources.
                switch (signature) {
                    case "void <init>()" -> {}
                    case "void lock()" -> lock(-receiver.id, true);
                    case "void unlock()" -> lock(-receiver.id, false);
                    default -> throw unsupported("ReentrantLock API " + signature);
                }
                return null;
            }
            if (method.getSignature().equals("<java.util.Objects: java.lang.Object requireNonNull(java.lang.Object)>")) {
                return ref(args.get(0));
            }
            // Ordinary, unmodified System.out/err. No user-visible use of their
            // monitor is allowed. Evaluate callbacks before discarding text.
            if (owner.equals("java.io.PrintStream") && (method.getName().equals("println")
                    || method.getName().equals("print"))) {
                if (!signature.equals("void println(java.lang.String)") && !signature.equals("void print(java.lang.String)")) {
                    for (var arg : args) format(arg);
                }
                return null;
            }
            if (method.getSignature().equals("<java.lang.String: java.lang.String valueOf(java.lang.Object)>")) {
                return format(args.get(0));
            }
            throw unsupported("library call " + method);
        }

        private Object format(Object value) {
            if (LightMemory.raw(value) instanceof Expr || LightMemory.raw(value) instanceof Long) return value;
            value = LightMemory.use(value);
            if (value == Null.VALUE) return heap.literal(pascal.taie.ir.exp.StringLiteral.get("null"));
            if (!(value instanceof Ref r) || r.type.getName().equals("java.lang.String")) return value;
            if (!(r.type instanceof ClassType type)) throw unsupported("conversion to string of " + r.type);
            for (var k = type.getJClass(); k != null; k = k.getSuperClass()) {
                var method = k.getDeclaredMethod(Subsignature.get("java.lang.String toString()"));
                if (method != null) {
                    var old = site;
                    var result = call(new Target(method, r, List.of()));
                    site = old;
                    return result;
                }
            }
            throw unsupported("unresolved toString on " + type);
        }

        private Object call(Target target) {
            var calls = new ArrayList<>(site.calls());
            calls.add(site.index());
            return execute(target, List.copyOf(calls));
        }

        private Ref lambda(InvokeDynamic dynamic, List<Object> captured) {
            var bootstrap = dynamic.getBootstrapMethodRef();
            if (!bootstrap.getDeclaringClass().getName().equals("java.lang.invoke.LambdaMetafactory")
                    || !bootstrap.getName().equals("metafactory") || !dynamic.getMethodName().equals("run")
                    || !dynamic.getType().getName().equals("java.lang.Runnable")
                    || !(dynamic.getBootstrapArgs().get(1) instanceof MethodHandle handle)) {
                throw unsupported("invokedynamic " + bootstrap);
            }
            var method = handle.getMethodRef().resolveNullable();
            Ref receiver = null;
            switch (handle.getKind()) {
                case REF_invokeStatic -> {}
                case REF_invokeVirtual, REF_invokeInterface, REF_invokeSpecial -> {
                    if (captured.isEmpty()) throw unsupported("unbound method reference");
                    receiver = ref(captured.get(0));
                    captured = captured.subList(1, captured.size());
                    if (handle.getKind() != MethodHandle.Kind.REF_invokeSpecial) {
                        method = dispatch(receiver, handle.getMethodRef());
                    }
                }
                default -> throw unsupported("method handle " + handle);
            }
            if (method == null || !method.isApplication()) throw unsupported("lambda target " + handle);
            var result = heap.allocate(dynamic.getType(), tid);
            result.lambda = new Target(method, receiver, captured);
            return result;
        }

        void bind(Ref thread, Ref work) { thread.runnable = work; }

        Ref runnable(Ref thread) { return thread.runnable; }

        Target worker(Ref object) {
            if (object.lambda != null) return object.lambda;
            if (!(object.type instanceof ClassType type)) throw unsupported("non-class Runnable");
            for (var k = type.getJClass(); k != null; k = k.getSuperClass()) {
                if (k.getName().equals(THREAD)) {
                    if (runnable(object) != null && (object.creator != tid || handles.containsKey(object))) {
                        throw unsupported("uncertain Thread target lifetime");
                    }
                    if (runnable(object) != null && isThread(runnable(object))) {
                        throw unsupported("Thread used as a Runnable with an independent lifetime");
                    }
                    return runnable(object) == null ? null : worker(runnable(object));
                }
                var run = k.getDeclaredMethod(Subsignature.get("void run()"));
                if (run != null) return new Target(run, object, List.of());
            }
            throw unsupported("unresolved Runnable.run on " + type);
        }

        void start(Ref child) {
            if (initializing) throw unsupported("start during class initialization");
            if (child.creator != tid || handles.containsKey(child)) throw unsupported("repeated or cross-thread start");
            if (depth >= bounds.maxThreadDepth()) truncate("MAX_THREAD_DEPTH");
            if (tasks.size() >= bounds.maxThreads()) {
                threadLimit = true;
                throw unsupported("MAX_THREADS");
            }
            var task = new Task(this, child, worker(child));
            if (heap.context != null) {
                heap.context.start(tid, site, task.entry());
                task.birth = Expr.and(birth, path.guard());
            }
            memory.start(task.tid);
            handles.put(child, task.tid);
            tasks.add(task);
            emit(CREATE, task.tid);
        }
    }
}
