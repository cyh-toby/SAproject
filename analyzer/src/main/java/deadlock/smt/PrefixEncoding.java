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
    private final List<ThreadTrace> threads = new ArrayList<>();
    private final List<Occurrence> locks = new ArrayList<>();
    private final List<Gap> gaps = new ArrayList<>();
    private final int firstJoinTarget;

    private static final class ThreadTrace {
        final List<Occurrence> events = new ArrayList<>();
        final List<BooleanFormula> waits = new ArrayList<>();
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

        Occurrence(Event event, IntegerFormula time, BooleanFormula done) {
            this.event = event;
            this.time = time;
            this.done = done;
        }
    }

    private record Gap(BooleanFormula reachable, Event event, String reason) {}

    PrefixEncoding(FormulaManager formulas, ProverEnvironment prover, ShutdownNotifier shutdown,
                   JavaInts ints, EventGraph graph) throws InterruptedException {
        this.prover = prover;
        this.shutdown = shutdown;
        this.ints = ints;
        // Thread.currentThread() is a valid handle even in main. Sync handles
        // are only issued by CREATE, so a raw zero must remain invalid there.
        firstJoinTarget = graph.javaThreads() ? 0 : 1;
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
            // Each unfinished event gets its own positive placeholder, outside the prefix.
            prover.addConstraint(b.or(e.done, z.equal(time, z.makeNumber(1L + event.id()))));
            times.add(time);
            threads.get(event.tid()).events.add(e);
            if (event.kind() == CREATE) {
                // Mutually exclusive paths can reuse a child id. Only a completed CREATE
                // supplies its birth time, and no further CREATE may complete for this id.
                var child = threads.get(event.arg().value());
                prover.addConstraint(b.implication(e.done, z.equal(child.birth, horizon)));
                child.birth = b.ifThenElse(e.done, time, child.birth);
            }
            if (event.kind() == REQUIRE) locks.add(e);
        }
        if (times.size() > 1) prover.addConstraint(z.distinct(times));
    }

    SmtEncoder.Result solve(Bounds bounds) throws Exception {
        encodePrefixes(bounds);
        encodeIntervals();
        encodeReleasesAndJoins();
        var members = new ArrayList<BooleanFormula>();
        for (ThreadTrace thread : threads) {
            // Every selected member needs a pending wait on another selected member (or itself).
            // Having a front already implies the thread was created and has not exited.
            prover.addConstraint(b.implication(thread.member, b.or(thread.waits)));
            members.add(thread.member);
        }
        prover.push(b.or(members));
        shutdown.shutdownIfNecessary();
        if (!prover.isUnsat()) {
            try (Model model = prover.getModel()) {
                return new SmtEncoder.Result(decode(model), null);
            }
        }
        // Unsupported suffixes cannot invalidate a legal witness. For a negative result,
        // however, an unsupported operation reachable at the frontier matters.
        prover.pop();
        if (!gaps.isEmpty()) {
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
                }
                var next = e.event.kind() == EXIT ? horizon : e.time;
                previous = b.ifThenElse(guard, next, previous);
            }
        }
        if (iterations.size() > bounds.maxIterations()) {
            prover.addConstraint(z.lessOrEquals(z.sum(iterations), z.makeNumber(bounds.maxIterations())));
        }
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
                if (r.event.kind() != RELEASE) continue;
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
                var disjoint = b.or(z.lessThan(a.end, other.time), z.lessThan(other.end, a.time));
                prover.addConstraint(b.implication(b.and(a.done, other.done, same), disjoint));
                waitOnLock(a, other, same);
                waitOnLock(other, a, same);
            }
        }
    }

    private void waitOnLock(Occurrence request, Occurrence owner, BooleanFormula same) {
        threads.get(request.event.tid()).waits.add(b.and(request.front, same, owner.held,
                threads.get(owner.event.tid()).member));
    }

    private void encodeReleasesAndJoins() throws InterruptedException {
        for (ThreadTrace thread : threads) {
            for (Occurrence e : thread.events) {
                shutdown.shutdownIfNecessary();
                if (e.event.kind() == RELEASE) {
                    var matches = new ArrayList<BooleanFormula>();
                    var holds = new ArrayList<BooleanFormula>();
                    for (Occurrence a : thread.events) {
                        if (a == e) break;
                        if (a.event.kind() != REQUIRE) continue;
                        // A matched release time is globally unique and already has the same lock.
                        matches.add(b.and(a.done, z.equal(a.end, e.time)));
                        holds.add(b.and(a.held, ints.equal(a.event.arg(), e.event.arg())));
                    }
                    prover.addConstraint(b.implication(e.done, b.or(matches)));
                    gaps.add(new Gap(b.and(e.front, b.not(b.or(holds))), e.event,
                            "release without ownership"));
                } else if (e.event.kind() == JOIN) {
                    var valid = new ArrayList<BooleanFormula>();
                    var complete = new ArrayList<BooleanFormula>();
                    for (int child = firstJoinTarget; child < threads.size(); child++) {
                        var target = threads.get(child);
                        var same = ints.equal(e.event.arg(), Expr.constant(child));
                        if (b.isFalse(same)) continue;
                        var created = b.and(same, z.lessThan(target.birth, horizon));
                        valid.add(created);
                        complete.add(b.and(created, z.lessThan(target.exit, e.time)));
                        thread.waits.add(b.and(e.front, created, target.member));
                    }
                    prover.addConstraint(b.implication(e.done, b.or(complete)));
                    gaps.add(new Gap(b.and(e.front, b.not(b.or(valid))), e.event, "invalid join handle"));
                }
            }
        }
    }

    private Candidate decode(Model model) throws InterruptedException {
        var inputs = ints.decode(model);
        var cache = new IdentityHashMap<Expr, Integer>();
        var ordered = new TreeMap<BigInteger, Step>();
        var waiting = new HashMap<Integer, Step>();
        int start = -1;
        for (ThreadTrace thread : threads) {
            boolean selected = Boolean.TRUE.equals(model.evaluate(thread.member));
            for (Occurrence e : thread.events) {
                shutdown.shutdownIfNecessary();
                var event = e.event;
                var time = model.evaluate(e.time);
                if (time.signum() >= 0 && !(selected && ints.holds(model, e.front))) continue;
                var step = new Step(event.tid(), event.kind(), event.site(), event.arg().evaluate(inputs, cache));
                if (time.signum() < 0) {
                    ordered.put(time, step);
                } else {
                    waiting.put(event.tid(), step);
                    if (start < 0) start = event.tid();
                }
            }
        }
        var owners = new HashMap<Integer, Integer>();
        for (Step step : ordered.values()) {
            if (step.kind() == REQUIRE) owners.put(step.arg(), step.tid());
            if (step.kind() == RELEASE) owners.remove(step.arg());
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
        return new Candidate(inputs, List.copyOf(ordered.values()), walk.subList(visited.get(tid), walk.size()));
    }
}
