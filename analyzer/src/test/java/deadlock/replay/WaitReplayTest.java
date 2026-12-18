package deadlock.replay;

import deadlock.Analyzer;
import deadlock.model.Candidate;
import deadlock.model.Candidate.Step;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.SharedGraph;
import deadlock.model.SourceSite;
import deadlock.report.Report;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static deadlock.model.Bounds.DEFAULT;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Check certificates directly, without trusting the solver or running a target JVM. */
class WaitReplayTest {
    private final List<Event> trace = new ArrayList<>();
    private final List<Step> prefix = new ArrayList<>();
    private final Map<Integer, SharedGraph.Location> locations = new HashMap<>();

    private Step event(int tid, Event.Kind kind, int arg) {
        int id = trace.size();
        var site = new SourceSite("run", id, 1, List.of(), 0);
        if (kind == WRITE || kind == READ) locations.put(id, new SharedGraph.Location("field", null));
        trace.add(new Event(id, tid, kind, site, Expr.ONE,
                kind == READ ? Expr.input(0) : Expr.constant(arg), false, ""));
        return new Step(tid, kind, site, arg, id);
    }

    private int done(int tid, Event.Kind kind, int arg) {
        var step = event(tid, kind, arg);
        prefix.add(step);
        return step.eventId();
    }

    private Candidate global(Map<Integer, Integer> wakes, Step... blocked) {
        return new Candidate(List.of(), prefix, List.of(), List.of(blocked), wakes);
    }

    private Candidate ring(Map<Integer, Integer> wakes, Step... members) {
        return new Candidate(List.of(), prefix, List.of(members), List.of(), wakes);
    }

    private String check(Candidate candidate) {
        int count = 1 + trace.stream().mapToInt(Event::tid).max().orElseThrow();
        var graph = new EventGraph(List.of(), trace, count, List.of(), true);
        var compiled = new SharedGraph(graph, 1, locations, Map.of(), 0, 0);
        var replay = SharedReplay.check(compiled, DEFAULT, candidate);
        var status = candidate.blocked().isEmpty() ? Analyzer.Status.DEADLOCK : Analyzer.Status.GLOBAL_BLOCKED;
        var result = new Analyzer.Result(status, "", graph, candidate, replay.waits(), 0, 0, 0,
                new SharedGraph.Details(1, 0, 0, 0, 0, replay.accesses()));
        var bytes = new ByteArrayOutputStream();
        Report.print(new PrintStream(bytes), "run", DEFAULT, Map.of(), result);
        return bytes.toString();
    }

    private void reject(Candidate candidate) {
        assertThrows(IllegalArgumentException.class, () -> check(candidate));
    }

    @Test
    void notificationDoesNotTransferOwnershipAndOnlyANotifiedWaiterCanFormALockCycle() {
        done(0, CREATE, 1);
        done(0, REQUIRE, 7);
        int wait = done(0, WAIT, 7);
        done(1, REQUIRE, 7);
        done(1, WRITE, 42); // heap projection leaves a hole in the event ids
        int signal = done(1, NOTIFY, 7);
        var resume = event(0, REACQUIRE, 7);
        var join = event(1, JOIN, 0);
        var match = Map.of(wait, signal);
        var report = check(ring(match, resume, join));
        assertTrue(report.contains("woke T0 (wait e" + wait + ")"));
        assertTrue(report.contains("Cycle: T0 --monitor #7--> T1 --join--> T0"));
        reject(ring(Map.of(), resume, join));
        reject(ring(Map.of(wait, signal, 90, 91), resume, join));
        reject(global(match, resume, join)); // neither member is awaiting notification
    }

    @Test
    void aSleepingThreadHasNoLockWaitEdgeEvenIfAnotherThreadHoldsTheMonitor() {
        done(0, CREATE, 1);
        done(0, REQUIRE, 7);
        done(0, WAIT, 7);
        done(1, REQUIRE, 7);
        var resume = event(0, REACQUIRE, 7);
        var join = event(1, JOIN, 0);
        reject(ring(Map.of(), resume, join));
        check(global(Map.of(), resume, join));
    }

    @Test
    void everyWaitNeedsItsOwnWakeupAndAReleaseBeforeReturning() {
        done(0, CREATE, 1);
        done(0, REQUIRE, 7);
        int first = done(0, WAIT, 7);
        done(1, REQUIRE, 7);
        int signal = done(1, NOTIFY, 7);
        done(1, RELEASE, 7);
        done(1, EXIT, 0);
        done(0, REACQUIRE, 7);
        done(0, READ, 0);
        int second = done(0, WAIT, 7);
        var resume = event(0, REACQUIRE, 7);
        var report = check(global(Map.of(first, signal), resume));
        assertTrue(report.contains("wait e" + second + " still awaiting notification"));
        assertFalse(report.contains("Cycle:"));
        reject(global(Map.of(second, signal), resume));
        reject(global(Map.of(first, signal, second, signal), resume));
        var forged = new ArrayList<>(prefix);
        forged.add(5, forged.remove(7)); // reacquire before release
        reject(new Candidate(List.of(), forged, List.of(), List.of(resume), Map.of(first, signal)));
    }

    @Test
    void notifySelectsExactlyOneAndNotifyAllMustSelectEveryEligibleThread() {
        done(0, CREATE, 1);
        done(0, CREATE, 2);
        done(1, REQUIRE, 7);
        int one = done(1, WAIT, 7);
        done(2, REQUIRE, 7);
        int two = done(2, WAIT, 7);
        done(0, REQUIRE, 7);
        int signal = done(0, NOTIFY, 7);
        var first = event(1, REACQUIRE, 7);
        var second = event(2, REACQUIRE, 7);
        var join = event(0, JOIN, 2);
        var all = Map.of(one, signal, two, signal);
        String report = check(global(Map.of(one, signal), join, first, second));
        assertTrue(report.contains("Global blockage:"));
        assertTrue(report.contains("notified by e" + signal + ", monitor held by T0"));
        assertTrue(report.contains("awaiting exit of T2"));
        reject(global(Map.of(), join, first, second));
        reject(ring(all, join, second));
        var step = prefix.get(signal);
        trace.set(signal, new Event(signal, 0, NOTIFY_ALL, step.site(), Expr.ONE, Expr.constant(7), false, ""));
        prefix.set(signal, new Step(0, NOTIFY_ALL, step.site(), 7, signal));
        check(ring(all, join, second));
        reject(ring(Map.of(two, signal), join, second));
    }

    @Test
    void aNotificationCannotBeSavedOrRedirectedToAnotherMonitor() {
        done(0, CREATE, 1);
        done(0, REQUIRE, 7);
        int early = done(0, NOTIFY, 7);
        int wait = done(0, WAIT, 7);
        done(1, REQUIRE, 8);
        int other = done(1, NOTIFY_ALL, 8);
        done(1, RELEASE, 8);
        done(1, EXIT, 0);
        var resume = event(0, REACQUIRE, 7);
        assertTrue(check(global(Map.of(), resume)).contains("lost notification"));
        reject(global(Map.of(wait, early), resume));
        reject(global(Map.of(wait, other), resume));
    }

    @Test
    void anAwakenedThreadWithAFreeMonitorPreventsGlobalBlockage() {
        done(0, CREATE, 1);
        done(0, CREATE, 2);
        done(1, REQUIRE, 7);
        int wait = done(1, WAIT, 7);
        done(2, REQUIRE, 8);
        done(2, WAIT, 8);
        done(0, REQUIRE, 7);
        int signal = done(0, NOTIFY, 7);
        done(0, RELEASE, 7);
        done(0, EXIT, 0);
        var ready = event(1, REACQUIRE, 7);
        var asleep = event(2, REACQUIRE, 8);
        var match = Map.of(wait, signal);
        reject(global(match, ready, asleep));
        reject(global(match, asleep));
        reject(global(match, asleep, asleep));
    }

    @Test
    void truncatedThreadIsNotBlocked() {
        done(0, CREATE, 1);
        done(0, REQUIRE, 7);
        done(0, WAIT, 7);
        var asleep = event(0, REACQUIRE, 7);
        var cut = event(1, CUT, 0);
        reject(global(Map.of(), asleep, cut));
        reject(global(Map.of(), asleep));
    }

    @Test
    void aThreadMustOwnTheMonitorToSignal() {
        done(0, CREATE, 1);
        done(1, REQUIRE, 7);
        int wait = done(1, WAIT, 7);
        int signal = done(0, NOTIFY, 7);
        done(0, EXIT, 0);
        done(1, REACQUIRE, 7);
        reject(ring(Map.of(wait, signal), event(1, JOIN, 1)));
    }
}
