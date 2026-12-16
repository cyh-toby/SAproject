package deadlock.smt;

import deadlock.model.Bounds;
import deadlock.model.Candidate.Step;
import deadlock.model.Event;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.SourceSite;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static deadlock.model.Event.Kind.*;
import static deadlock.model.Expr.*;
import static deadlock.model.Expr.Op.*;
import static org.junit.jupiter.api.Assertions.*;

/** Hand-built traces keep the solver checks independent of CFG lowering and expansion. */
class SmtEncoderTest {
    private static final Expr X = input(0);
    private static final Expr POSITIVE = of(GT, X, ZERO);
    private static final List<EventGraph.Input> INPUTS = List.of(new EventGraph.Input("x", false));
    private static final SmtEncoder.Result NO_CYCLE = new SmtEncoder.Result(null, null);

    private static class Graph {
        final List<Event> events = new ArrayList<>();
        int threads = 1;

        Graph add(int tid, Event.Kind kind, int arg) {
            return add(tid, kind, constant(arg), ONE);
        }

        Graph add(int tid, Event.Kind kind, Expr arg, Expr guard) {
            int id = events.size();
            var site = new SourceSite("method", id, id + 1, List.of(), 0);
            events.add(new Event(id, tid, kind, site, guard, arg, kind == CUT, "unsupported"));
            if (kind == CREATE) threads = Math.max(threads, arg.value() + 1);
            return this;
        }

        Graph locks(int tid, int... order) {
            for (int lock : order) add(tid, lock > 0 ? REQUIRE : RELEASE, Math.abs(lock));
            return add(tid, EXIT, 0);
        }

        EventGraph graph() {
            return new EventGraph(INPUTS, events, threads);
        }

        SmtEncoder.Result solve() throws Exception {
            return SmtEncoder.solve(graph(), Bounds.DEFAULT, 10_000);
        }
    }

    @Test
    void l1AndL2RequireAnExecutablePrefix() throws Exception {
        var l1 = new Graph().add(0, CREATE, 1).locks(0, 1, 2, -2, -1).locks(1, 2, 1, -1, -2);
        var witness = l1.solve().candidate();
        assertEquals(2, witness.cycle().size());
        assertEquals(3, witness.prefix().size());
        assertEquals(CREATE, witness.prefix().get(0).kind());
        var l2 = new Graph().add(0, CREATE, 1).locks(0, 1, 2, -2, -1).locks(1, 1, 2, -2, -1);
        assertEquals(NO_CYCLE, l2.solve());
        var outer = new Graph().add(0, CREATE, 1)
                .locks(0, 3, 1, 2, -2, -1, -3).locks(1, 3, 2, 1, -1, -2, -3);
        assertEquals(NO_CYCLE, outer.solve());
    }

    @Test
    void l4ToL6HandleSelfWaitCreationOrderAndNonStackRelease() throws Exception {
        assertEquals(1, new Graph().locks(0, 1, 1).solve().candidate().cycle().size());
        assertEquals(NO_CYCLE, new Graph().locks(0, 1, -1, 1, -1).solve());
        var l5 = new Graph().add(0, REQUIRE, 1).add(0, CREATE, 1)
                .locks(0, 2, -2, -1).locks(1, 1, -1, 2, 1, -1, -2);
        assertEquals(NO_CYCLE, l5.solve());
        var safe = new Graph().add(0, CREATE, 1).locks(0, 1, -1, 2, -2).locks(1, 2, 1, -1, -2);
        assertEquals(NO_CYCLE, safe.solve());
        var unsafe = new Graph().add(0, CREATE, 1).locks(0, 1, 2, -1, -2).locks(1, 2, 1, -1, -2);
        assertNotNull(unsafe.solve().candidate());
        assertEquals(NO_CYCLE, new Graph().locks(0, 1, 2, -1, -2).solve());
    }

    @Test
    void j1UsesOneInputAndKeepsTheReleaseOutsideThePrefix() throws Exception {
        var graph = new Graph().add(0, REQUIRE, 1).add(0, CREATE, 1)
                .add(0, JOIN, 1).locks(0, -1)
                .add(1, REQUIRE, ONE, POSITIVE).add(1, RELEASE, ONE, POSITIVE).add(1, EXIT, 0);
        var witness = graph.solve().candidate();
        assertTrue(witness.inputs().get(0) > 0);
        assertEquals(List.of(REQUIRE, CREATE), witness.prefix().stream().map(Step::kind).toList());
        assertEquals(List.of(JOIN, REQUIRE), witness.cycle().stream().map(Step::kind).toList());
        assertEquals(NO_CYCLE, SmtEncoder.solve(graph.graph(), Bounds.DEFAULT, 0, Map.of(0, -1)));
        var safe = new Graph().add(0, REQUIRE, 1).add(0, CREATE, 1)
                .add(0, RELEASE, 1).add(0, JOIN, 1).add(0, EXIT, 0).locks(1, 1, -1);
        assertEquals(NO_CYCLE, safe.solve());
    }

    @Test
    void sharedChildIdUsesOnlyTheCompletedCreationSite() throws Exception {
        var graph = new Graph().add(0, REQUIRE, 1)
                .add(0, CREATE, ONE, POSITIVE).add(0, CREATE, ONE, of(LT, X, ZERO))
                .add(0, JOIN, ONE, of(NE, X, ZERO)).locks(0, -1).locks(1, 1, -1);
        for (int x : List.of(1, -1)) {
            var witness = SmtEncoder.solve(graph.graph(), Bounds.DEFAULT, 0, Map.of(0, x)).candidate();
            assertEquals(List.of(REQUIRE, CREATE), witness.prefix().stream().map(Step::kind).toList());
            assertEquals(x > 0 ? 1 : 2, witness.prefix().get(1).site().index());
            assertEquals(List.of(JOIN, REQUIRE), witness.cycle().stream().map(Step::kind).toList());
        }
        var absent = new Graph().add(0, CREATE, ONE, POSITIVE).add(0, CREATE, ONE, of(LT, X, ZERO))
                .add(0, EXIT, 0).locks(1, 1, 1);
        assertEquals(NO_CYCLE, SmtEncoder.solve(absent.graph(), Bounds.DEFAULT, 0, Map.of(0, 0)));

        // Even a malformed graph cannot complete two births to reach this self-wait.
        var duplicate = new Graph().add(0, CREATE, 1).add(0, CREATE, 1).locks(0, 1, 1).add(1, EXIT, 0);
        assertEquals(NO_CYCLE, duplicate.solve());
    }

    @Test
    void successfulJoinNeedsAnEarlierExitWithoutImplicitUnlock() throws Exception {
        var ordered = new Graph().add(0, CREATE, 1).add(0, JOIN, 1).add(0, CREATE, 2)
                .add(0, EXIT, 0).locks(1, 1, 2, -2, -1).locks(2, 2, 1, -1, -2);
        assertEquals(NO_CYCLE, ordered.solve());
        var heldOnExit = new Graph().add(0, CREATE, 1).add(0, JOIN, 1)
                .locks(0, 1, 1).locks(1, 1);
        assertEquals(NO_CYCLE, heldOnExit.solve());
    }

    @Test
    void b1CountsCompletedIterationsAcrossThreads() throws Exception {
        var graph = new Graph().add(0, ITER, 0).add(0, ITER, 0).add(0, ITER, 0)
                .add(0, REQUIRE, 1).add(0, CREATE, 1).add(0, JOIN, 1).locks(0, -1)
                .add(1, ITER, 0).locks(1, 1, -1);
        assertNotNull(graph.solve().candidate());
        assertEquals(NO_CYCLE, SmtEncoder.solve(graph.graph(), new Bounds(4, 3, 3, 16), 0));
    }

    @Test
    void onlyReachableGapsMatterAndConfirmedCyclesTakePriority() throws Exception {
        var invalid = new Graph().add(0, RELEASE, 1).add(0, EXIT, 0);
        assertTrue(invalid.solve().unknownReason().contains("release"));
        var badJoin = new Graph().add(0, JOIN, 0).add(0, EXIT, 0);
        assertTrue(badJoin.solve().unknownReason().contains("join"));
        var guarded = new Graph().add(0, CUT, ZERO, POSITIVE).add(0, EXIT, ZERO, not(POSITIVE));
        assertTrue(guarded.solve().unknownReason().contains("unsupported"));
        assertEquals(NO_CYCLE, SmtEncoder.solve(guarded.graph(), Bounds.DEFAULT, 0, Map.of(0, 0)));
        var independent = new Graph().add(0, CREATE, 1).add(0, CUT, 0).locks(1, 1, 1);
        assertNotNull(independent.solve().candidate());
    }

    @Test
    void partialModelsStillSelectOneFrontierWithALocation() throws Exception {
        var cuts = new Graph().add(0, CUT, ZERO, POSITIVE).add(0, CUT, ZERO, not(POSITIVE));
        assertTrue(cuts.solve().unknownReason().contains("unsupported at T0 method"));
        var graph = new Graph().add(0, REQUIRE, 1)
                .add(0, REQUIRE, ONE, POSITIVE).add(0, REQUIRE, ONE, not(POSITIVE)).add(0, EXIT, 0);
        var witness = graph.solve().candidate();
        assertEquals(witness.inputs().get(0) > 0 ? 1 : 2, witness.cycle().get(0).site().index());
    }

    @Test
    void symbolicLockEqualityUsesJavaIntSemantics() throws Exception {
        var graph = new Graph().add(0, REQUIRE, of(ADD, X, ONE), ONE)
                .add(0, REQUIRE, Integer.MIN_VALUE).add(0, EXIT, 0);
        var witness = graph.solve().candidate();
        assertEquals(List.of(Integer.MAX_VALUE), witness.inputs());
        assertEquals(Integer.MIN_VALUE, witness.cycle().get(0).arg());
        var negative = of(EQ, X, constant(-7));
        var remainder = of(EQ, of(REM, X, constant(3)), constant(-1));
        var shift = of(EQ, of(USHR, X, constant(33)), constant(-7 >>> 1));
        assertTrue(SmtEncoder.feasible(INPUTS, and(negative, and(remainder, shift)), 0));
        assertFalse(SmtEncoder.feasible(List.of(new EventGraph.Input("x", true)), negative, 0));
    }
}
