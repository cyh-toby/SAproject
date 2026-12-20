package deadlock.smt;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Candidate.Step;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import org.sosy_lab.common.ShutdownNotifier;
import org.sosy_lab.java_smt.api.BooleanFormula;
import org.sosy_lab.java_smt.api.BooleanFormulaManager;
import org.sosy_lab.java_smt.api.FormulaManager;
import org.sosy_lab.java_smt.api.IntegerFormulaManager;
import org.sosy_lab.java_smt.api.Model;
import org.sosy_lab.java_smt.api.NumeralFormula.IntegerFormula;
import org.sosy_lab.java_smt.api.ProverEnvironment;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.TreeMap;

import static deadlock.model.Event.Kind.*;

/** All state is local to a single invocation and a single Z3 context. */
final class PrefixEncoding {
    private final BooleanFormulaManager b;
    private final IntegerFormulaManager z;
    private final IntegerFormula horizon;
    private final ProverEnvironment prover;
    private final ShutdownNotifier shutdown;
    private final JavaInts ints;
    private final SharedMemory memory;
    private final List<ThreadTrace> threads = new ArrayList<>();
    private final List<Occurrence> locks = new ArrayList<>();
    private final List<Gap> gaps = new ArrayList<>();
    private final boolean javaThreads;
    private final WaitSetEncoding waitSets;
    private final List<BooleanFormula> asleep = new ArrayList<>();

    private static final class ThreadTrace {
        final List<Occurrence> events = new ArrayList<>();
        final List<BooleanFormula> waits = new ArrayList<>();
        final List<BooleanFormula> blocked = new ArrayList<>();
        final BooleanFormula member;
        IntegerFormula birth;
        IntegerFormula exit;

        ThreadTrace(BooleanFormula member, IntegerFormula birth) {
            this.member = member;
            this.birth = birth;
        }
    }

    private static final class Occurrence {
        final Event event;
        final IntegerFormula time;
        final BooleanFormula done;
        BooleanFormula front;
        IntegerFormula end; // REQUIRE interval end, or H if still held
        BooleanFormula held;
        BooleanFormula notified; // only on REACQUIRE
        IntegerFormula resolvedJoin;

        Occurrence(Event event, IntegerFormula time, BooleanFormula done) {
            this.event = event;
            this.time = time;
            this.done = done;
        }
    }

    private record Gap(BooleanFormula reachable, Event event, String reason) {}

    PrefixEncoding(FormulaManager formulas, ProverEnvironment prover, ShutdownNotifier shutdown,
                   JavaInts ints, EventGraph graph) throws InterruptedException {
        this(formulas, prover, shutdown, ints, graph, null);
    }

    PrefixEncoding(FormulaManager formulas, ProverEnvironment prover, ShutdownNotifier shutdown,
                   JavaInts ints, EventGraph graph, SharedMemory memory) throws InterruptedException {
        this.memory = memory;
        this.prover = prover;
        this.shutdown = shutdown;
        this.ints = ints;
        // Thread.currentThread() is a valid handle even in main. Sync handles
        // are only issued by CREATE, so a raw zero must remain invalid there.
        javaThreads = graph.javaThreads();
        waitSets = memory != null && graph.events().stream().anyMatch(e -> e.kind() == WAIT)
                ? new WaitSetEncoding(formulas, prover, shutdown) : null;
        b = formulas.getBooleanFormulaManager();
        z = formulas.getIntegerFormulaManager();
        horizon = z.makeNumber(0);
        for (int tid = 0; tid < graph.threadCount(); tid++) {
            var birth = tid == 0 ? z.makeNumber(-1L - graph.events().size()) : horizon;
            threads.add(new ThreadTrace(b.makeVariable("member_" + tid), birth));
        }
        var times = new ArrayList<IntegerFormula>();
        for (Event event : graph.events()) {
            shutdown.shutdownIfNecessary();
            var time = z.makeVariable("t_" + event.id());
            var e = new Occurrence(event, time, z.lessThan(time, horizon));
            if (memory != null) memory.register(event, time, e.done);
            // Each unfinished event gets its own positive placeholder, outside the prefix.
            prover.addConstraint(b.or(e.done, z.equal(time, z.makeNumber(1L + event.id()))));
            if (!graph.javaThreads()) times.add(time);
            threads.get(event.tid()).events.add(e);
            if (event.kind() == CREATE) {
                // Mutually exclusive paths can reuse a child id. Only a completed CREATE
                // supplies its birth time, and no further CREATE may complete for this id.
                var child = threads.get(event.arg().value());
                prover.addConstraint(b.implication(e.done, z.equal(child.birth, horizon)));
                child.birth = b.ifThenElse(e.done, time, child.birth);
            }
            var kind = event.kind();
            if (kind.acquires()) locks.add(e);
            if (waitSets != null && (kind == WAIT || kind == REACQUIRE || kind.signals())) {
                e.notified = waitSets.register(event, time, e.done);
            }
        }
        // Java program order, births, successful joins and conflicting
        // critical sections are strictly ordered. SharedMemory also orders
        // conflicting accesses. Decode can linearize ties by thread id.
        if (times.size() > 1) prover.addConstraint(z.distinct(times));
    }

    SmtEncoder.Result solve(Bounds bounds) throws Exception {
        return solve(bounds, false);
    }

    SmtEncoder.Result solve(Bounds bounds, boolean witnessOnly) throws Exception {
        encodePrefixes(bounds);
        if (memory != null) memory.encode();
        if (waitSets != null) waitSets.encode();
        boolean paired = javaThreads && pairConcreteLocks();
        if (!paired && (waitSets != null || (javaThreads && memory == null))) paired = pairGuardedLocks();
        if (!paired) encodeIntervals();
        encodeReleasesAndJoins(paired);
        var members = new ArrayList<BooleanFormula>();
        for (ThreadTrace thread : threads) {
            // Every selected member needs a pending wait on another selected member (or itself).
            // Having a front already implies the thread was created and has not exited.
            prover.addConstraint(b.implication(thread.member, b.or(thread.waits)));
            members.add(thread.member);
        }
        var cycle = waitSets != null && singleMonitorWithoutJoinCycle() ? b.makeFalse() : b.or(members);
        var global = globalBlockage();
        if (memory != null && memory.hasWeakUpdates()) {
            // Refine for any possible finding, including a wait-loop cutoff.
            prover.push(witnessOnly ? b.or(cycle, global)
                    : b.or(cycle, global, b.or(gaps.stream().map(Gap::reachable).toList())));
            shutdown.shutdownIfNecessary();
            boolean excluded = prover.isUnsat();
            prover.pop();
            if (excluded) return new SmtEncoder.Result(null, null);
            memory.refine();
        }
        prover.push(cycle);
        shutdown.shutdownIfNecessary();
        if (!prover.isUnsat()) {
            try (Model model = prover.getModel()) {
                return new SmtEncoder.Result(decode(model, false), null);
            }
        }
        // Unsupported suffixes cannot invalidate a legal witness. For a negative result,
        // however, an unsupported operation reachable at the frontier matters.
        prover.pop();
        if (waitSets != null) {
            prover.push(global);
            shutdown.shutdownIfNecessary();
            if (!prover.isUnsat()) {
                try (Model model = prover.getModel()) {
                    return new SmtEncoder.Result(decode(model, true), null);
                }
            }
            prover.pop();
        }
        if (!witnessOnly && !gaps.isEmpty()) {
            if (memory != null) {
                var retries = gaps.stream().filter(g -> Event.WAIT_DEPTH.equals(g.reason))
                        .map(Gap::reachable).toList();
                if (!retries.isEmpty()) {
                    prover.push(b.or(retries));
                    shutdown.shutdownIfNecessary();
                    boolean feasible = !prover.isUnsat();
                    prover.pop();
                    if (feasible) return new SmtEncoder.Result(null, Event.WAIT_DEPTH, true);
                    if (retries.size() == gaps.size()) return new SmtEncoder.Result(null, null);
                }
            }
            prover.addConstraint(b.or(gaps.stream().map(Gap::reachable).toList()));
            shutdown.shutdownIfNecessary();
            if (!prover.isUnsat()) {
                try (Model model = prover.getModel()) {
                    var gap = gaps.stream().filter(g -> ints.holds(model, g.reachable))
                            .findFirst().orElseThrow();
                    return new SmtEncoder.Result(null,
                            gap.reason + " at T" + gap.event.tid() + " " + gap.event.site());
                }
            }
        }
        return new SmtEncoder.Result(null, null);
    }

    // With just one reentrant lock its owner cannot block on a second
    // resource unless it can join. Ignore join-only launchers if no other
    // thread ever joins them. Notification waits still need the global query.
    private boolean singleMonitorWithoutJoinCycle() {
        var joins = threads.stream().flatMap(t -> t.events.stream())
                .filter(e -> e.event.kind() == JOIN).toList();
        var launchers = new java.util.BitSet();
        for (var join : joins) launchers.set(join.event.tid());
        for (var join : joins) {
            var target = join.event.arg();
            if (target.op() != Expr.Op.CONST || target.value() < 0 || launchers.get(target.value())) return false;
        }
        for (var lock : locks) {
            if (launchers.get(lock.event.tid()) || lock.event.arg().op() != Expr.Op.CONST
                    || lock.event.arg().value() != locks.get(0).event.arg().value()) return false;
        }
        return true;
    }

    // Every born thread must have exited or be genuinely unable to advance.
    // No CUT (including a bound), ordinary instruction, or ready reacquisition
    // on a free monitor can satisfy this query. Require a notification waiter
    // to distinguish it from an ordinary cycle or an abandoned explicit lock.
    private BooleanFormula globalBlockage() {
        if (waitSets == null) return b.makeFalse();
        var conditions = new ArrayList<BooleanFormula>();
        conditions.add(b.or(asleep));
        for (var thread : threads) {
            conditions.add(b.or(z.equal(thread.birth, horizon), z.lessThan(thread.exit, horizon),
                    b.or(thread.blocked)));
        }
        return b.and(conditions);
    }

    private void encodePrefixes(Bounds bounds) throws InterruptedException {
        var iterations = new ArrayList<IntegerFormula>();
        for (ThreadTrace thread : threads) {
            // Carry the most recent guard-selected time across skipped events. Only
            // a negative predecessor allows progress. H denotes no birth or a prior EXIT.
            var previous = thread.birth;
            thread.exit = horizon;
            for (Occurrence e : thread.events) {
                shutdown.shutdownIfNecessary();
                var guard = ints.guard(e.event.guard());
                e.front = b.and(guard, z.lessThan(previous, horizon), b.not(e.done));
                prover.addConstraint(b.implication(e.done, b.and(guard, z.lessThan(previous, e.time))));
                switch (e.event.kind()) {
                    case EXIT -> thread.exit = b.ifThenElse(e.done, e.time, thread.exit);
                    case CUT -> {
                        prover.addConstraint(b.not(e.done));
                        if (e.event.unknown()) gaps.add(new Gap(e.front, e.event, e.event.reason()));
                    }
                    case ITER -> iterations.add(b.ifThenElse(e.done, z.makeNumber(1), horizon));
                    case REACQUIRE -> {
                        var waiting = b.and(e.front, b.not(e.notified));
                        asleep.add(waiting);
                        thread.blocked.add(waiting);
                    }
                }
                var next = e.event.kind() == EXIT ? horizon : e.time;
                previous = b.ifThenElse(guard, next, previous);
            }
        }
        if (iterations.size() > bounds.maxIterations()) {
            prover.addConstraint(z.lessOrEquals(z.sum(iterations), z.makeNumber(bounds.maxIterations())));
        }
        if (memory != null && threads.size() > bounds.maxThreads()) {
            var creates = threads.stream().flatMap(t -> t.events.stream())
                    .filter(e -> e.event.kind() == CREATE).toList();
            var count = z.sum(creates.stream().map(e -> b.ifThenElse(e.done, z.makeNumber(1), horizon)).toList());
            var cap = z.makeNumber(bounds.maxThreads() - 1);
            prover.addConstraint(z.lessOrEquals(count, cap));
            for (var e : creates) {
                gaps.add(new Gap(b.and(e.front, z.equal(count, cap)), e.event, "MAX_THREADS"));
            }
        }
    }

    /**
     * On unconditional Java traces, the expander already collapsed re-entry.
     * Match each release to its unique acquisition by lock, not by stack order
     * (explicit locks may be released out of order). Reject the fast path
     * before asserting anything if the input needs symbolic pairing.
     */
    private boolean pairConcreteLocks() throws InterruptedException {
        var releases = new IdentityHashMap<Occurrence, Occurrence>();
        for (var thread : threads) {
            var open = new HashMap<Integer, Occurrence>();
            for (var e : thread.events) {
                var kind = e.event.kind();
                if (!kind.acquires() && !kind.releases()) continue;
                if (e.event.guard() != Expr.ONE || e.event.arg().op() != Expr.Op.CONST) return false;
                int key = e.event.arg().value();
                if (kind.acquires()) {
                    if (open.put(key, e) != null) return false;
                } else {
                    var acquire = open.remove(key);
                    if (acquire == null) return false;
                    releases.put(acquire, e);
                }
            }
        }
        var byLock = new HashMap<Integer, List<Occurrence>>();
        for (var a : locks) {
            shutdown.shutdownIfNecessary();
            var r = releases.get(a);
            a.end = r == null ? horizon : b.ifThenElse(r.done, r.time, horizon);
            a.held = r == null ? a.done : b.and(a.done, b.not(r.done));
            var earlier = byLock.computeIfAbsent(a.event.arg().value(), k -> new ArrayList<>());
            for (var other : earlier) {
                if (other.event.tid() != a.event.tid()) conflict(a, other, b.makeTrue());
            }
            earlier.add(a);
        }
        return true;
    }

    // A Java monitor has a concrete identity even on a guarded branch. Track
    // ownership forward and share the next-release expression across adjacent
    // acquisitions in reverse. This avoids quadratic local matching on retries.
    private boolean pairGuardedLocks() throws InterruptedException {
        for (var thread : threads) for (var e : thread.events) {
            var k = e.event.kind();
            if ((k.acquires() || k.releases()) && e.event.arg().op() != Expr.Op.CONST) return false;
        }
        var byLock = new HashMap<Integer, List<Occurrence>>();
        for (var thread : threads) {
            var owns = new HashMap<Integer, BooleanFormula>();
            for (var e : thread.events) {
                shutdown.shutdownIfNecessary();
                var kind = e.event.kind();
                if (!kind.acquires() && !kind.releases()) continue;
                int key = e.event.arg().value();
                var before = owns.getOrDefault(key, b.makeFalse());
                if (kind.acquires()) {
                    prover.addConstraint(b.implication(e.done, b.not(before)));
                    owns.put(key, b.or(e.done, before));
                } else {
                    prover.addConstraint(b.implication(e.done, before));
                    gaps.add(new Gap(b.and(e.front, b.not(before)), e.event, "release without ownership"));
                    owns.put(key, b.and(b.not(e.done), before));
                }
            }
            var next = new HashMap<Integer, IntegerFormula>();
            for (int i = thread.events.size() - 1; i >= 0; i--) {
                var e = thread.events.get(i);
                var kind = e.event.kind();
                if (!kind.acquires() && !kind.releases()) continue;
                shutdown.shutdownIfNecessary();
                int key = e.event.arg().value();
                var end = next.getOrDefault(key, horizon);
                if (kind.releases()) {
                    next.put(key, b.ifThenElse(e.done, e.time, end));
                } else {
                    e.end = end;
                    e.held = b.and(e.done, z.equal(end, horizon));
                    var others = byLock.computeIfAbsent(key, k -> new ArrayList<>());
                    for (var other : others) {
                        if (other.event.tid() != e.event.tid()) conflict(e, other, b.makeTrue());
                    }
                    others.add(e);
                }
            }
        }
        return true;
    }

    private void encodeIntervals() throws InterruptedException {
        // Reverse selection picks the first completed release of the same lock in this
        // thread. Disjointness below ensures two acquisitions cannot claim one release.
        for (Occurrence a : locks) {
            shutdown.shutdownIfNecessary();
            a.end = horizon;
            var local = threads.get(a.event.tid()).events;
            for (int i = local.size() - 1; i >= 0; --i) {
                var r = local.get(i);
                if (r == a) break;
                if (!r.event.kind().releases()) continue;
                var same = ints.equal(a.event.arg(), r.event.arg());
                if (!b.isFalse(same)) a.end = b.ifThenElse(b.and(r.done, same), r.time, a.end);
            }
            a.held = b.and(a.done, z.equal(a.end, horizon));
        }
        for (int i = 0; i < locks.size(); i++) {
            shutdown.shutdownIfNecessary();
            var a = locks.get(i);
            for (int j = 0; j < i; j++) {
                var other = locks.get(j);
                var same = ints.equal(a.event.arg(), other.event.arg());
                if (b.isFalse(same)) continue;
                conflict(a, other, same);
            }
        }
    }

    private void conflict(Occurrence a, Occurrence other, BooleanFormula same) throws InterruptedException {
        var disjoint = b.or(z.lessThan(a.end, other.time), z.lessThan(other.end, a.time));
        prover.addConstraint(b.implication(b.and(a.done, other.done, same), disjoint));
        waitOnLock(a, other, same);
        waitOnLock(other, a, same);
    }

    private void waitOnLock(Occurrence request, Occurrence owner, BooleanFormula same) {
        if (waitSets != null && request.event.tid() == owner.event.tid()) return;
        var blocked = b.and(request.front, same, owner.held);
        if (request.notified != null) blocked = b.and(blocked, request.notified);
        var thread = threads.get(request.event.tid());
        thread.waits.add(b.and(blocked, threads.get(owner.event.tid()).member));
        if (waitSets != null) thread.blocked.add(blocked);
    }

    private void encodeReleasesAndJoins(boolean paired) throws InterruptedException {
        for (ThreadTrace thread : threads) {
            for (Occurrence e : thread.events) {
                shutdown.shutdownIfNecessary();
                // A paired release can only be reached after its acquisition.
                if (e.event.kind().releases() && !paired) {
                    var matches = new ArrayList<BooleanFormula>();
                    var holds = new ArrayList<BooleanFormula>();
                    for (Occurrence a : thread.events) {
                        if (a == e) break;
                        if (!a.event.kind().acquires()) continue;
                        var same = ints.equal(a.event.arg(), e.event.arg());
                        if (b.isFalse(same)) continue;
                        // A completed time is unique within this thread. The
                        // interval already selects releases of the same lock.
                        matches.add(b.and(a.done, z.equal(a.end, e.time)));
                        holds.add(b.and(a.held, same));
                    }
                    prover.addConstraint(b.implication(e.done, b.or(matches)));
                    gaps.add(new Gap(b.and(e.front, b.not(b.or(holds))), e.event,
                            "release without ownership"));
                } else if (e.event.kind() == JOIN) {
                    if (memory != null && memory.joinTargets(e.event) != null) {
                        encodeLateJoin(thread, e, memory.joinTargets(e.event));
                        continue;
                    }
                    var valid = new ArrayList<BooleanFormula>();
                    var complete = new ArrayList<BooleanFormula>();
                    for (int child = javaThreads ? 0 : 1; child < threads.size(); child++) {
                        var target = threads.get(child);
                        var same = ints.equal(e.event.arg(), Expr.constant(child));
                        if (b.isFalse(same)) continue;
                        var created = b.and(same, z.lessThan(target.birth, horizon));
                        valid.add(created);
                        complete.add(b.and(created, z.lessThan(target.exit, e.time)));
                        thread.waits.add(b.and(e.front, created, target.member));
                        if (waitSets != null) {
                            thread.blocked.add(b.and(e.front, created, z.equal(target.exit, horizon)));
                        }
                    }
                    prover.addConstraint(b.implication(e.done, b.or(complete)));
                    gaps.add(new Gap(b.and(e.front, b.not(b.or(valid))), e.event, "invalid join handle"));
                }
            }
        }
    }

    /** Exactly one of the guarded starts of a Thread object can occur.
     * A join that runs before that start returns immediately (-1). */
    private void encodeLateJoin(ThreadTrace thread, Occurrence join, List<Integer> targets)
            throws InterruptedException {
        join.resolvedJoin = z.makeNumber(-1);
        for (int id : targets) {
            var target = threads.get(id);
            // A return-before-start and the CREATE cannot share a tick.
            prover.addConstraint(b.not(z.equal(target.birth, join.time)));
            var born = b.and(z.lessThan(target.birth, horizon), z.lessThan(target.birth, join.time));
            join.resolvedJoin = b.ifThenElse(born, z.makeNumber(id), join.resolvedJoin);
            prover.addConstraint(b.implication(b.and(join.done, born), z.lessThan(target.exit, join.time)));
            thread.waits.add(b.and(join.front, born, target.member));
            if (waitSets != null) thread.blocked.add(b.and(join.front, born, z.equal(target.exit, horizon)));
        }
    }

    private Candidate decode(Model model, boolean global) throws InterruptedException {
        var inputs = ints.decode(model);
        var cache = new IdentityHashMap<Expr, Integer>();
        var ticks = new TreeMap<BigInteger, List<Step>>();
        var waiting = new HashMap<Integer, Step>();
        int start = -1;
        for (ThreadTrace thread : threads) {
            boolean selected = global || Boolean.TRUE.equals(model.evaluate(thread.member));
            for (Occurrence e : thread.events) {
                shutdown.shutdownIfNecessary();
                var event = e.event;
                var time = model.evaluate(e.time);
                if (time.signum() >= 0 && !(selected && ints.holds(model, e.front))) continue;
                int arg = e.resolvedJoin == null ? event.arg().evaluate(inputs, cache)
                        : model.evaluate(e.resolvedJoin).intValueExact();
                var step = new Step(event.tid(), event.kind(), event.site(), arg,
                        memory == null ? -1 : event.id());
                if (time.signum() < 0) {
                    ticks.computeIfAbsent(time, k -> new ArrayList<>()).add(step);
                } else {
                    waiting.put(event.tid(), step);
                    if (start < 0) start = event.tid();
                }
            }
        }
        var ordered = ticks.values().stream().flatMap(List::stream).toList();
        var wakes = waitSets == null ? java.util.Map.<Integer, Integer>of() : waitSets.decode(model);
        if (global) {
            var frontier = new TreeMap<>(waiting);
            return new Candidate(inputs, ordered, List.of(), List.copyOf(frontier.values()), wakes);
        }
        var owners = new HashMap<Integer, Integer>();
        for (Step step : ordered) {
            if (step.kind().acquires()) owners.put(step.arg(), step.tid());
            if (step.kind().releases()) owners.remove(step.arg());
        }
        // The selected set can include tails and multiple rings. Stop at the first repeat.
        var visited = new HashMap<Integer, Integer>();
        var walk = new ArrayList<Step>();
        int tid = start;
        while (!visited.containsKey(tid)) {
            visited.put(tid, walk.size());
            var step = waiting.get(tid);
            walk.add(step);
            tid = step.kind() == JOIN ? step.arg() : owners.get(step.arg());
        }
        return new Candidate(inputs, ordered, walk.subList(visited.get(tid), walk.size()), List.of(), wakes);
    }
}
