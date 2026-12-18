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
        Step pendingWait; // retained until the monitor has been reacquired
        boolean notified;

        boolean alive() { return depth >= 0 && !ended; }
        boolean inWaitSet() { return pendingWait != null && !notified; }
    }

    private final List<ThreadState> threads = new ArrayList<>();
    private final Map<Integer, Step> owners = new HashMap<>();
    private final Map<Integer, Integer> wakeups;
    private final Bounds bounds;
    private int started = 1;
    private int iterations;

    private JavaReplay(EventGraph graph, Bounds bounds, Map<Integer, Integer> wakeups) {
        this.bounds = bounds;
        this.wakeups = new HashMap<>(wakeups);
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
        var replay = new JavaReplay(graph, bounds, candidate.wakeups());
        for (var step : candidate.prefix()) replay.complete(step);
        if (!replay.wakeups.isEmpty()) throw new IllegalArgumentException("Unmatched wakeups " + replay.wakeups);
        if (!candidate.blocked().isEmpty()) {
            if (!candidate.cycle().isEmpty()) throw new IllegalArgumentException("Mixed blockage and cycle");
            replay.checkGlobal(candidate.blocked());
            return List.of();
        }
        return replay.checkRing(candidate.cycle());
    }

    private ThreadState thread(int tid) {
        if (tid < 0 || tid >= threads.size()) throw new IllegalArgumentException("Unknown thread T" + tid);
        return threads.get(tid);
    }

    private ThreadState verifyNext(Step step) {
        var t = thread(step.tid());
        if (!t.alive() || t.pc >= t.trace.size()) {
            throw new IllegalArgumentException("Thread cannot perform " + step);
        }
        Event expected = t.trace.get(t.pc);
        if ((step.eventId() >= 0 && step.eventId() != expected.id())
                || step.kind() != expected.kind() || !expected.site().equals(step.site())
                || step.arg() != expected.arg().value()) {
            throw new IllegalArgumentException("Expected " + expected + ", received " + step);
        }
        if ((step.kind() == Event.Kind.REACQUIRE) != (t.pendingWait != null)
                || t.pendingWait != null && step.arg() != t.pendingWait.arg()) {
            throw new IllegalArgumentException("Unpaired monitor reacquisition at " + step);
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
            case REQUIRE, REACQUIRE -> {
                if (t.inWaitSet()) throw new IllegalArgumentException("Reacquiring before notification at " + step);
                if (owners.putIfAbsent(arg, step) != null) {
                    throw new IllegalArgumentException("Lock unavailable at " + step);
                }
                t.pendingWait = null;
                t.notified = false;
            }
            case RELEASE, WAIT -> {
                requireOwnership(step);
                owners.remove(arg);
                if (step.kind() == Event.Kind.WAIT) t.pendingWait = step;
            }
            case NOTIFY, NOTIFY_ALL -> signal(step);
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

    private void requireOwnership(Step step) {
        var held = owners.get(step.arg());
        if (held == null || held.tid() != step.tid()) {
            throw new IllegalArgumentException("Operation by non-owner at " + step);
        }
        if (step.kind() != Event.Kind.RELEASE && (step.arg() <= 0 || step.eventId() < 0)) {
            throw new IllegalArgumentException("Invalid monitor or event id at " + step);
        }
    }

    private void signal(Step step) {
        requireOwnership(step);
        int eligible = 0;
        int selected = 0;
        for (var thread : threads) {
            if (!thread.inWaitSet() || thread.pendingWait.arg() != step.arg()) continue;
            eligible++;
            // Consume the proposed match only at the actual notification.
            // Any invented, early or cross-monitor pair remains unconsumed.
            if (wakeups.remove(thread.pendingWait.eventId(), step.eventId())) {
                thread.notified = true;
                selected++;
            }
        }
        int required = step.kind() == Event.Kind.NOTIFY ? Math.min(1, eligible) : eligible;
        if (selected != required) throw new IllegalArgumentException("Invalid notification at " + step);
    }

    /** Null denotes a thread still in the wait set, with no unique blocker. */
    private Wait blockedBy(Step pending) {
        var t = verifyNext(pending);
        if (t.inWaitSet()) return null;
        if (pending.kind() == Event.Kind.JOIN && thread(pending.arg()).alive()) {
            return new Wait(pending, pending.arg(), null);
        }
        if (pending.kind().acquires()) {
            var held = owners.get(pending.arg());
            if (held != null && held.tid() != pending.tid()) return new Wait(pending, held.tid(), held);
        }
        throw new IllegalArgumentException("No blocking operation at " + pending);
    }

    private void checkGlobal(List<Step> frontier) {
        var members = new HashSet<Integer>();
        boolean waiting = false;
        for (var step : frontier) {
            if (!members.add(step.tid())) throw new IllegalArgumentException("Repeated frontier " + step);
            if (blockedBy(step) == null) waiting = true;
        }
        if (!waiting) throw new IllegalArgumentException("No thread awaiting notification");
        for (int tid = 0; tid < threads.size(); tid++) {
            if (thread(tid).alive() && !members.contains(tid)) {
                throw new IllegalArgumentException("Missing live thread T" + tid);
            }
        }
    }

    private List<Wait> checkRing(List<Step> ring) {
        if (ring.isEmpty()) throw new IllegalArgumentException("Empty wait cycle");
        var members = new HashSet<Integer>();
        var waits = new ArrayList<Wait>();
        for (int i = 0; i < ring.size(); i++) {
            var pending = ring.get(i);
            if (!members.add(pending.tid())) throw new IllegalArgumentException("Repeated member " + pending);
            int successor = ring.get((i + 1) % ring.size()).tid();
            var wait = blockedBy(pending);
            if (wait == null || wait.owner() != successor) {
                throw new IllegalArgumentException("No wait on T" + successor + " at " + pending);
            }
            waits.add(wait);
        }
        return List.copyOf(waits);
    }
}
