package deadlock.replay;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Candidate.Step;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.replay.WitnessChecker.Wait;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Replay a proposed interleaving of the Java front end's fixed local traces.
 * Local bytecode evaluation (including monitor recursion) has already happened.
 * Reconstruct thread and lock state independently of solver times and intervals.
 */
public final class JavaReplay {
    private static final class ThreadState {
        final List<Event> trace = new ArrayList<>();
        int depth = -1; // unstarted
        int pc;
        boolean ended;
    }

    private final List<ThreadState> threads = new ArrayList<>();
    private final Map<Integer, Step> owners = new HashMap<>();
    private final Bounds bounds;
    private int started = 1;
    private int iterations;

    private JavaReplay(EventGraph graph, Bounds bounds) {
        this.bounds = bounds;
        if (graph.threadCount() < 1) throw new IllegalArgumentException("Missing main thread");
        for (int i = 0; i < graph.threadCount(); i++) threads.add(new ThreadState());
        threads.get(0).depth = 0;
        for (var event : graph.events()) {
            if (event.guard() != Expr.ONE || event.arg().op() != Expr.Op.CONST) {
                throw new IllegalArgumentException("Expected a fixed Java trace at " + event.site());
            }
            thread(event.tid()).trace.add(event);
        }
    }

    public static List<Wait> check(EventGraph graph, Bounds bounds, Candidate candidate) {
        if (candidate.inputs().size() != graph.inputs().size()) {
            throw new IllegalArgumentException("Wrong number of entry arguments");
        }
        var replay = new JavaReplay(graph, bounds);
        for (var step : candidate.prefix()) replay.complete(step);
        return replay.checkRing(candidate.cycle());
    }

    private ThreadState thread(int tid) {
        if (tid < 0 || tid >= threads.size()) throw new IllegalArgumentException("Unknown thread T" + tid);
        return threads.get(tid);
    }

    private ThreadState verifyNext(Step step) {
        var t = thread(step.tid());
        if (t.depth < 0 || t.ended || t.pc >= t.trace.size()) {
            throw new IllegalArgumentException("Thread cannot perform " + step);
        }
        Event expected = t.trace.get(t.pc);
        if (step.kind() != expected.kind() || !expected.site().equals(step.site())
                || step.arg() != expected.arg().value()) {
            throw new IllegalArgumentException("Expected " + expected + ", received " + step);
        }
        if (step.site().calls().size() > bounds.maxCallDepth()) {
            throw new IllegalArgumentException("Call depth exceeded at " + step);
        }
        return t;
    }

    private void complete(Step step) {
        var t = verifyNext(step);
        int arg = step.arg();
        switch (step.kind()) {
            case CREATE -> {
                var child = thread(arg);
                if (child.depth >= 0 || started >= bounds.maxThreads() || t.depth >= bounds.maxThreadDepth()) {
                    throw new IllegalArgumentException("Invalid thread creation at " + step);
                }
                child.depth = t.depth + 1;
                started++;
            }
            case JOIN -> {
                if (!thread(arg).ended) throw new IllegalArgumentException("Premature join at " + step);
            }
            case REQUIRE -> {
                if (owners.putIfAbsent(arg, step) != null) {
                    throw new IllegalArgumentException("Lock unavailable at " + step);
                }
            }
            case RELEASE -> {
                var held = owners.get(arg);
                if (held == null || held.tid() != step.tid()) {
                    throw new IllegalArgumentException("Release by non-owner at " + step);
                }
                owners.remove(arg);
            }
            case ITER -> {
                if (++iterations > bounds.maxIterations()) {
                    throw new IllegalArgumentException("Global loop budget exceeded at " + step);
                }
            }
            case EXIT -> t.ended = true;
            case CUT -> throw new IllegalArgumentException("Cannot cross a cut at " + step);
        }
        t.pc++;
    }

    private List<Wait> checkRing(List<Step> ring) {
        if (ring.isEmpty()) throw new IllegalArgumentException("Empty wait cycle");
        var members = new HashSet<Integer>();
        var waits = new ArrayList<Wait>();
        for (int i = 0; i < ring.size(); i++) {
            var pending = ring.get(i);
            verifyNext(pending);
            if (!members.add(pending.tid())) throw new IllegalArgumentException("Repeated member " + pending);
            int successor = ring.get((i + 1) % ring.size()).tid();
            // Each successor is itself checked as a live, blocked thread in this loop.
            if (pending.kind() == Event.Kind.JOIN && pending.arg() == successor) {
                waits.add(new Wait(pending, successor, null));
            } else if (pending.kind() == Event.Kind.REQUIRE) {
                var held = owners.get(pending.arg());
                // Java monitors and ReentrantLock cannot block their current owner.
                if (held == null || held.tid() != successor || successor == pending.tid()) {
                    throw new IllegalArgumentException("Invalid lock wait at " + pending);
                }
                waits.add(new Wait(pending, successor, held));
            } else {
                throw new IllegalArgumentException("No wait on T" + successor + " at " + pending);
            }
        }
        return List.copyOf(waits);
    }
}
