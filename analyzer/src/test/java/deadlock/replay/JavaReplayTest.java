package deadlock.replay;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Candidate.Step;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.SourceSite;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static deadlock.model.Bounds.DEFAULT;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class JavaReplayTest {
    private static Step step(int tid, Event.Kind kind, int index, int arg) {
        return new Step(tid, kind, new SourceSite("worker" + tid, index, -1, List.of(), 0), arg);
    }

    private static EventGraph graph(Step... localSteps) {
        var events = new ArrayList<Event>();
        int count = 1;
        for (var s : localSteps) {
            count = Math.max(count, s.tid() + 1);
            events.add(new Event(events.size(), s.tid(), s.kind(), s.site(),
                    Expr.ONE, Expr.constant(s.arg()), false, ""));
        }
        return new EventGraph(List.of(new EventGraph.Input("x", false)), events, count, List.of(), true);
    }

    private static Candidate witness(List<Step> prefix, Step... waits) {
        return new Candidate(List.of(42), prefix, List.of(waits));
    }

    private static void reject(EventGraph graph, Candidate bad) {
        assertThrows(IllegalArgumentException.class, () -> JavaReplay.check(graph, DEFAULT, bad));
    }

    @Test
    void checksThreadLocalOrderAndKeepsTheCurrentAcquisition() {
        var start2 = step(0, CREATE, 0, 2);
        var earlier = step(0, REQUIRE, 1, -7);
        var release = step(0, RELEASE, 2, -7);
        var held = step(0, REQUIRE, 3, -7);
        var start1 = step(0, CREATE, 4, 1);
        var join = step(0, JOIN, 5, 1);
        var wait = step(1, REQUIRE, 0, -7);
        var cut = step(2, CUT, 0, 0);
        var graph = graph(start2, earlier, release, held, start1, join, wait, cut);
        var prefix = List.of(start2, earlier, release, held, start1);
        var valid = witness(prefix, join, wait);
        assertEquals(List.of(new WitnessChecker.Wait(join, 1, null),
                        new WitnessChecker.Wait(wait, 0, held)),
                JavaReplay.check(graph, DEFAULT, valid));
        reject(graph, new Candidate(List.of(), prefix, valid.cycle()));
        reject(graph, witness(prefix));
        reject(graph, witness(prefix, join, wait, join, wait));
        reject(graph, witness(prefix, join, step(1, REQUIRE, 0, -8)));
        reject(graph, witness(prefix, join, step(1, REQUIRE, 1, -7)));
        reject(graph, witness(List.of(start2, held, start1), join, wait));
        reject(graph, witness(List.of(start2, earlier, release, held, start1, join), join, wait));
        reject(graph, witness(List.of(start2, earlier, release, held, start1, cut), join, wait));
        assertThrows(IllegalArgumentException.class,
                () -> JavaReplay.check(graph, new Bounds(4, 4, 3, 2), valid));
    }

    @Test
    void requiresExitBeforeSuccessfulJoinAndAllowsMainToWaitOnItself() {
        var start = step(0, CREATE, 0, 1);
        var join = step(0, JOIN, 1, 1);
        var self = step(0, JOIN, 2, 0);
        var done = step(1, EXIT, 0, 0);
        var graph = graph(start, join, self, done);
        assertEquals(List.of(new WitnessChecker.Wait(self, 0, null)),
                JavaReplay.check(graph, DEFAULT, witness(List.of(start, done, join), self)));
        reject(graph, witness(List.of(start, join, done), self));
        reject(graph, witness(List.of(done, start, join), self));
        reject(graph, witness(List.of(start, done, join, done), self));
        reject(graph(start, start, self, done), witness(List.of(start, start), self));
    }

    @Test
    void rejectsNonOwnersBlockedProgressAndSpuriousSelfLock() {
        var start = step(0, CREATE, 0, 1);
        var take = step(0, REQUIRE, 1, 7);
        var self = step(0, JOIN, 2, 0);
        for (var op : List.of(REQUIRE, RELEASE)) {
            var illegal = step(1, op, 0, 7);
            reject(graph(start, take, self, illegal), witness(List.of(start, take, illegal), self));
        }
        var again = step(0, REQUIRE, 2, 7);
        reject(graph(take, again), witness(List.of(take), again));
    }

    @Test
    void checksCombinedIterationAndCreationDepth() {
        var start = step(0, CREATE, 0, 1);
        var first = step(0, ITER, 1, 0);
        var second = step(1, ITER, 0, 0);
        var join = step(0, JOIN, 2, 1);
        var parent = step(1, JOIN, 1, 0);
        var graph = graph(start, first, join, second, parent);
        var candidate = witness(List.of(start, second, first), join, parent);
        assertEquals(2, JavaReplay.check(graph, new Bounds(0, 2, 1, 2), candidate).size());
        for (var bounds : List.of(new Bounds(0, 1, 1, 2), new Bounds(0, 2, 0, 2))) {
            assertThrows(IllegalArgumentException.class, () -> JavaReplay.check(graph, bounds, candidate));
        }
    }

    @Test
    void checksCallDepthAtThePendingRequest() {
        var site = new SourceSite("helper", 2, -1, List.of(4), 0);
        var self = new Step(0, JOIN, site, 0);
        var candidate = witness(List.of(), self);
        assertEquals(1, JavaReplay.check(graph(self), DEFAULT, candidate).size());
        assertThrows(IllegalArgumentException.class, () ->
                JavaReplay.check(graph(self), new Bounds(0, 0, 0, 1), candidate));
    }
}
