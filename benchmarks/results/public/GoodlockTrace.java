import gov.nasa.jpf.JPF;
import gov.nasa.jpf.ListenerAdapter;
import gov.nasa.jpf.jvm.bytecode.JVMInvokeInstruction;
import gov.nasa.jpf.jvm.bytecode.MONITORENTER;
import gov.nasa.jpf.jvm.bytecode.MONITOREXIT;
import gov.nasa.jpf.search.Search;
import gov.nasa.jpf.vm.ElementInfo;
import gov.nasa.jpf.vm.Instruction;
import gov.nasa.jpf.vm.MethodInfo;
import gov.nasa.jpf.vm.NotDeadlockedProperty;
import gov.nasa.jpf.vm.ThreadInfo;
import gov.nasa.jpf.vm.VM;
import javato.activetesting.igoodlock.DeadlockCycleInfo;
import javato.activetesting.igoodlock.GoodlockDS;
import javato.activetesting.reentrant.IgnoreRentrantLock;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/** A JPF trace collector and adapter for the original CalFuzzer iGoodlock engine. */
public final class GoodlockTrace extends ListenerAdapter {
    record Event(char op, int iid, int tid, int lock, String site) {}
    record Report(String result, int cycles, long nanos) {}
    final Set<String> apps = new HashSet<>();
    final Map<Integer, Integer> heap = new HashMap<>();
    final Map<ThreadInfo, Integer> tids = new IdentityHashMap<>();
    final Map<String, Integer> iids = new HashMap<>();
    final List<Event> events = new ArrayList<>();
    final String target;
    String state = "INCOMPLETE";
    int nextLock, pending;
    // IgnoreRentrantLock uses a static javato ThreadLocal keyed by int.
    // Never reuse an id in a host JVM, even across blocked or failed trials.
    static int nextTid;
    boolean seenMain;

    GoodlockTrace(Path root, String target) throws Exception {
        this.target = target;
        try (var paths = Files.walk(root)) {
            paths.filter(p -> p.toString().endsWith(".class")).forEach(p -> {
                String name = root.relativize(p).toString().replace(File.separatorChar, '.');
                apps.add(name.substring(0, name.length() - 6));
            });
        }
        if (!apps.contains(target)) throw new IllegalArgumentException("Missing target " + target);
    }
    void add(ThreadInfo t, int ref, char op, String site) {
        if (ref <= 0) throw new IllegalStateException("Invalid lock reference");
        int lock = heap.computeIfAbsent(ref, k -> ++nextLock);
        int tid = tids.computeIfAbsent(t, k -> ++nextTid);
        int iid = iids.computeIfAbsent(site, k -> iids.size() + 1);
        events.add(new Event(op, iid, tid, lock, site));
        if (op == '?') pending++;
    }
    @Override public void objectReleased(VM vm, ThreadInfo t, ElementInfo object) {
        heap.remove(object.getObjectRef());
    }
    @Override public void instructionExecuted(VM vm, ThreadInfo t, Instruction next, Instruction insn) {
        // A scheduling point can cause the same instruction to run twice.
        if (next == insn || !(insn instanceof MONITORENTER || insn instanceof MONITOREXIT)) return;
        if (!apps.contains(insn.getMethodInfo().getClassName())) return;
        if (insn instanceof MONITORENTER e) add(t, e.getLastLockRef(), '+', site(insn));
        else add(t, ((MONITOREXIT) insn).getLastLockRef(), '-', site(insn));
    }
    static String site(Instruction i) {
        return i.getMethodInfo().getFullName() + "@" + i.getPosition() + ":" + i.getLineNumber();
    }
    boolean sync(MethodInfo m) {
        return m != null && m.isSynchronized() && !m.isClinit() && apps.contains(m.getClassName());
    }
    void method(ThreadInfo t, MethodInfo m, char op) {
        if (!sync(m)) return;
        int ref = m.isStatic() ? m.getClassInfo().getClassObjectRef() : t.getTopFrame().getThis();
        add(t, ref, op, m.getFullName());
    }
    @Override public void methodEntered(VM vm, ThreadInfo t, MethodInfo m) {
        if ("main([Ljava/lang/String;)V".equals(m.getUniqueName()) && target.equals(m.getClassName())) seenMain = true;
        method(t, m, '+');
    }
    @Override public void methodExited(VM vm, ThreadInfo t, MethodInfo m) {
        method(t, m, '-');
    }
    void pending(VM vm) {
        // iGoodlock records lock *attempts*. Add terminal blocked requests once
        // after each thread's successful prefix; no further local event follows.
        for (ThreadInfo t : vm.getLiveThreads()) {
            if (!t.isBlocked()) continue;
            Instruction pc = t.getPC();
            if (pc instanceof MONITORENTER && apps.contains(pc.getMethodInfo().getClassName())) {
                add(t, t.getLockRef(), '?', site(pc));
            } else if (pc instanceof JVMInvokeInstruction call) {
                MethodInfo m = call.getInvokedMethod(t);
                if (sync(m)) add(t, t.getLockRef(), '?', m.getFullName());
            }
        }
    }
    @Override public void stateAdvanced(Search s) {
        var error = s.getCurrentError();
        if (error != null) {
            if (error.getProperty() instanceof NotDeadlockedProperty) {
                pending(s.getVM());
                state = "BLOCKED";
            }
            s.terminate();
        } else if (s.isEndState()) {
            state = "NORMAL";
            s.terminate();
        } else if (s.isIgnoredState() || !s.isNewState()) {
            s.terminate();
        }
    }
    @Override public void stateBacktracked(Search s) {
        state = "INCOMPLETE";
        s.terminate();
    }
    @Override public void searchConstraintHit(Search s) {
        state = "INCOMPLETE";
        s.terminate();
    }
    void validate() {
        if (!seenMain || "INCOMPLETE".equals(state)) throw new IllegalStateException("No first terminal trace");
        Map<Integer, Deque<Integer>> stacks = new HashMap<>();
        for (Event e : events) {
            var stack = stacks.computeIfAbsent(e.tid, k -> new ArrayDeque<>());
            if (e.op == '+') stack.push(e.lock);
            if (e.op == '-' && (stack.isEmpty() || stack.pop() != e.lock))
                throw new IllegalStateException("Unbalanced event " + e);
        }
        if (state.equals("NORMAL") && stacks.values().stream().anyMatch(s -> !s.isEmpty()))
            throw new IllegalStateException("Terminal trace contains unreleased monitors");
    }
    Report analyze() throws Exception {
        validate();
        Method find = GoodlockDS.class.getDeclaredMethod("findDeadlocks");
        find.setAccessible(true);
        long t0 = System.nanoTime();
        var gl = new GoodlockDS();
        var reentrant = new IgnoreRentrantLock();
        for (Event e : events) {
            if (e.op == '-') {
                if (reentrant.unlockAfter(e.tid, e.lock)) gl.unlock(e.iid, e.tid, e.lock);
            } else if (reentrant.lockBefore(e.tid, e.lock)) gl.lock(e.iid, e.tid, e.lock);
        }
        // Private original search, avoiding dumpDeadlocks() writing a shared file.
        var cycles = (List<?>) find.invoke(gl);
        long elapsed = System.nanoTime() - t0;
        var info = new DeadlockCycleInfo(cycles.size());
        for (Object cycle : cycles) {
            info.addACycle();
            ((javato.activetesting.igoodlock.Path) cycle).addCycleToDeadlockCycleInfo(info);
        }
        System.out.println("GL_CYCLES " + info.getCycles());
        return new Report(cycles.isEmpty() ? "NO_CANDIDATE" : "CANDIDATE", cycles.size(), elapsed);
    }
    public static void main(String[] args) {
        String name = args[3];
        Report report = new Report("UNKNOWN", -1, -1);
        GoodlockTrace trace = null;
        try {
            trace = new GoodlockTrace(Path.of(args[0]), name);
            // Use exactly the same site, model classes, target and arguments as the JPF run.
            var opts = new ArrayList<>(List.of(args[1], args[2], "+classpath=" + args[0], name));
            for (int i = 4; i < args.length; i++) opts.add(args[i]);
            JPF jpf = new JPF(opts.toArray(String[]::new));
            jpf.addListener(trace);
            jpf.run();
            report = trace.analyze();
        } catch (Exception | AssertionError | LinkageError problem) {
            problem.printStackTrace(System.out);
        }
        if (trace != null) {
            for (Event e : trace.events) System.out.printf("GL_EVT %s %d %d %d %s%n", e.op, e.iid, e.tid, e.lock, e.site);
        }
        System.out.printf("GOODLOCK\t%s\t%s\t%d\t%s\t%d\t%d\t%d%n", name, report.result, report.cycles,
                trace == null ? "INCOMPLETE" : trace.state, trace == null ? 0 : trace.events.size(),
                trace == null ? 0 : trace.pending, report.nanos);
    }
}
