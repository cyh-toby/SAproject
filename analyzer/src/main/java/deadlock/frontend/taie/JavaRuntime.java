package deadlock.frontend.taie;

import deadlock.model.Bounds;
import deadlock.model.Event;
import deadlock.model.Expr;
import deadlock.model.SourceSite;
import pascal.taie.World;
import pascal.taie.ir.exp.FieldAccess;
import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.InvokeDynamic;
import pascal.taie.ir.exp.InvokeInstanceExp;
import pascal.taie.ir.exp.MethodHandle;
import pascal.taie.ir.exp.NewInstance;
import pascal.taie.ir.proginfo.MethodRef;
import pascal.taie.ir.stmt.Invoke;
import pascal.taie.ir.stmt.New;
import pascal.taie.language.classes.JClass;
import pascal.taie.language.classes.JMethod;
import pascal.taie.language.classes.Subsignature;
import pascal.taie.language.type.ClassType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static deadlock.frontend.taie.JavaHeap.*;
import static deadlock.model.Event.Kind.*;

/** Java object identities, virtual dispatch, class initialization and modeled JDK calls. */
abstract class JavaRuntime {
    private static final String THREAD = "java.lang.Thread";
    private static final String OBJECT = "java.lang.Object";
    private static final String REENTRANT = "java.util.concurrent.locks.ReentrantLock";

    final Map<String, JMethod> methods;
    final Bounds bounds;
    final JavaHeap heap = new JavaHeap();
    final Map<String, JavaFrame.Code> code = new HashMap<>();
    final Set<String> initialized = new HashSet<>();
    final List<Event> events = new ArrayList<>();
    final List<Task> tasks = new ArrayList<>();

    JavaRuntime(Map<String, JMethod> methods, Bounds bounds) {
        this.methods = methods;
        this.bounds = bounds;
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

    abstract class Task {
        final int tid = tasks.size();
        final int parent;
        final int depth;
        final Ref thread;
        SharedHeap memory;
        final Target target;
        final Map<Ref, Integer> handles;
        final Map<Integer, Integer> holds = new HashMap<>();
        int iterations;
        boolean initializing;
        SourceSite site;

        Task(Task caller, Ref thread, Target target, SharedHeap memory) {
            this.memory = memory;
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

        abstract void expand();
        abstract void emit(Event.Kind kind, int arg);
        abstract void truncate(String reason);
        abstract void enterLoop();
        abstract Object execute(Target target, List<Integer> calls);
        abstract void start(Ref child);
        abstract void join(Ref receiver);

        private void lock(int id, boolean enter) {
            int count = holds.getOrDefault(id, 0);
            if (enter) {
                if (count == 0) emit(REQUIRE, id);
                holds.put(id, count + 1);
            } else {
                if (count == 0) throw unsupported("unlock without ownership");
                if (count == 1) {
                    emit(RELEASE, id);
                    holds.remove(id);
                } else holds.put(id, count - 1);
            }
        }

        void monitor(Ref receiver, boolean enter) {
            // Thread.join uses the target's own monitor internally.
            if (isThread(receiver) || receiver.lambda != null || receiver.type.getName().equals("java.io.PrintStream")) {
                throw unsupported("unsupported monitor on " + receiver.type);
            }
            lock(receiver.id, enter);
        }

        boolean parallel() { return tid != 0 || handles.size() > 1; }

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
                    execute(new Target(clinit, null, List.of()), site.calls());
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

        Ref base(JavaFrame frame, FieldAccess access) {
            var field = access.getFieldRef().resolve();
            if (!field.isApplication()) throw unsupported("external field " + field);
            if (access instanceof InstanceFieldAccess instance) return ref(frame.value(instance.getBase()));
            initialize(field.getDeclaringClass());
            return heap.classObject(field.getDeclaringClass().getType());
        }

        Ref allocate(New n) {
            if (!(n.getRValue() instanceof NewInstance instance)) throw unsupported("multidimensional array");
            var k = instance.getType().getJClass();
            if (!k.isApplication() && !Set.of(THREAD, OBJECT, REENTRANT).contains(k.getName())) {
                throw unsupported("allocation of " + k.getName());
            }
            initialize(k);
            return heap.allocate(instance.getType(), tid);
        }

        abstract boolean monitorCall(Ref receiver, String signature, List<Object> args);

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
                        var work = args.get(0);
                        memory = memory.bind(receiver, work == Null.VALUE ? null : ref(work));
                    }
                    case "java.lang.Thread currentThread()" -> { return thread; }
                    case "void start()" -> start(receiver);
                    case "void join()", "void join(long)" -> {
                        if (!args.isEmpty() && !args.get(0).equals(0L)) throw unsupported("timed join");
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
                        if (!(args.get(0) instanceof Long ms) || ms < 0) throw unsupported("invalid sleep");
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
            if (value instanceof Expr || value instanceof Long) return value;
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

        private Ref runnable(Ref thread) {
            if (thread.creator != tid && !memory.published.contains(thread)) {
                throw unsupported("uncertain Thread target lifetime");
            }
            return memory.runnables.get(thread);
        }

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
    }
}
