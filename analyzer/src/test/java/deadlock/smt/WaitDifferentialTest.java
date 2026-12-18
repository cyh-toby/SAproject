package deadlock.smt;

import deadlock.Analyzer;
import deadlock.model.Bounds;
import deadlock.model.Event;
import deadlock.model.Event.Kind;
import deadlock.model.EventGraph;
import deadlock.model.Expr;
import deadlock.model.Program;
import deadlock.model.SharedGraph;
import deadlock.model.SourceSite;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static deadlock.Analyzer.Status.GLOBAL_BLOCKED;
import static deadlock.Analyzer.Status.NO_DEADLOCK_WITHIN_BOUNDS;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

/** Compare the SC formula and certificate replay to an explicit one-monitor scheduler. */
class WaitDifferentialTest {
    // Worker indices are zero-based. The Java graph reserves T0 for the launcher.
    // Each worker holds the same monitor from entry to return except during wait.
    private record State(int owner, int ready, int asleep, List<Integer> pc) {}

    private static final class Oracle {
        final List<List<Kind>> bodies;
        final boolean chained;
        final Set<State> visited = new HashSet<>();
        final Set<List<Integer>> blockages = new HashSet<>();

        Oracle(List<List<Kind>> bodies, boolean chained) {
            this.bodies = bodies;
            this.chained = chained;
        }

        void search() {
            // Main touches no lock, so starting all workers first preserves
            // every possible ordering of their critical sections.
            int ready = chained ? 1 : (1 << bodies.size()) - 1;
            visit(new State(-1, ready, 0, Collections.nCopies(bodies.size(), 0)));
        }

        private void visit(State s) {
            if (!visited.add(s)) return;
            if (s.owner == -1) {
                if (s.ready == 0 && s.asleep != 0) {
                    var blocked = new ArrayList<Integer>();
                    for (int i = 0; i < bodies.size(); i++) {
                        blocked.add((s.asleep & (1 << i)) != 0 ? s.pc.get(i) - 1 : -1);
                    }
                    blockages.add(blocked);
                }
                // There is no handoff. Awakened threads and new entrants compete.
                for (int i = 0; i < bodies.size(); i++) {
                    int bit = 1 << i;
                    if ((s.ready & bit) == 0) continue;
                    int ready = s.ready ^ bit;
                    // Start the successor under the lock, before the first wait.
                    // The successor cannot enter until the predecessor releases.
                    if (chained && s.pc.get(i) == 0 && i + 1 < bodies.size()) ready |= bit << 1;
                    visit(new State(i, ready, s.asleep, s.pc));
                }
                return;
            }

            int i = s.owner;
            int at = s.pc.get(i);
            if (at == bodies.get(i).size()) {
                visit(new State(-1, s.ready, s.asleep, s.pc)); // return and release
                return;
            }
            var pc = new ArrayList<>(s.pc);
            pc.set(i, at + 1);
            switch (bodies.get(i).get(at)) {
                case WAIT -> visit(new State(-1, s.ready, s.asleep | (1 << i), pc));
                case NOTIFY_ALL -> visit(new State(i, s.ready | s.asleep, 0, pc));
                case NOTIFY -> {
                    if (s.asleep == 0) visit(new State(i, s.ready, 0, pc)); // lost
                    for (int t = 0; t < bodies.size(); t++) {
                        int bit = 1 << t;
                        if ((s.asleep & bit) != 0) visit(new State(i, s.ready | bit, s.asleep ^ bit, pc));
                    }
                }
                default -> throw new AssertionError("Unexpected action");
            }
        }
    }

    private static void emit(List<Event> events, int tid, Kind kind, int arg) {
        emit(events, tid, kind, arg, -1, Expr.ONE);
    }

    private static void emit(List<Event> events, int tid, Kind kind, int arg, int index, Expr guard) {
        var site = new SourceSite("worker" + tid, index, -1, List.of(), 0);
        events.add(new Event(events.size(), tid, kind, site, guard, Expr.constant(arg), false, ""));
    }

    private static Analyzer.Result solve(List<List<Kind>> bodies, boolean chained, boolean guarded) {
        var events = new ArrayList<Event>();
        // For the guarded variant, x == 73 selects the protocol. Otherwise
        // everyone just broadcasts and leaves. Inactive signals must not wake
        // any sleeper on the selected path.
        var inputs = guarded ? List.of(new EventGraph.Input("x", false)) : List.<EventGraph.Input>of();
        Expr active = guarded ? Expr.of(Expr.Op.EQ, Expr.input(0), Expr.constant(73)) : Expr.ONE;
        for (int tid = 1; tid <= (chained ? 1 : bodies.size()); tid++) emit(events, 0, CREATE, tid);
        emit(events, 0, EXIT, 0);
        for (int tid = 1; tid <= bodies.size(); tid++) {
            var body = bodies.get(tid - 1);
            emit(events, tid, REQUIRE, 7);
            if (chained && tid < bodies.size()) emit(events, tid, CREATE, tid + 1);
            for (int i = 0; i < body.size(); i++) {
                emit(events, tid, body.get(i), 7, i, active);
                if (body.get(i) == WAIT) emit(events, tid, REACQUIRE, 7, i, active);
            }
            if (guarded) emit(events, tid, NOTIFY_ALL, 7, -1, Expr.not(active));
            emit(events, tid, RELEASE, 7);
            emit(events, tid, EXIT, 0);
        }
        var graph = new EventGraph(inputs, events, bodies.size() + 1, List.of(), true);
        var shared = new SharedGraph(graph, 0, Map.of(), Map.of(), 0, 0);
        var expansion = new Program.JavaExpansion(inputs, Expr.ONE, null, (bounds, fixed, check) -> shared);
        var bounds = new Bounds(0, 0, bodies.size(), bodies.size() + 1);
        return Analyzer.analyzeShared(new Program("main", Map.of(), expansion), bounds);
    }

    private static void verify(Oracle oracle, boolean guarded) {
        var actual = solve(oracle.bodies, oracle.chained, guarded);
        String label = "chain=" + oracle.chained + " guarded=" + guarded + " " + oracle.bodies;
        var expected = oracle.blockages.isEmpty() ? NO_DEADLOCK_WITHIN_BOUNDS : GLOBAL_BLOCKED;
        assertEquals(expected, actual.status(), label + " " + actual.reason());
        if (expected == GLOBAL_BLOCKED) {
            if (guarded) assertEquals(List.of(73), actual.witness().inputs(), label);
            // Compare the exact waiting workers and dynamic wait sites,
            // including cases in which a second wait was reached.
            var frontier = new ArrayList<>(Collections.nCopies(oracle.bodies.size(), -1));
            for (var step : actual.witness().blocked()) {
                assertEquals(REACQUIRE, step.kind(), label);
                frontier.set(step.tid() - 1, step.site().index());
            }
            assertTrue(oracle.blockages.contains(frontier), label + " " + frontier);
        }
    }

    @Test
    void compareEveryProtocolWithAllItsSchedules() {
        var once = List.of(WAIT);
        var twice = List.of(WAIT, WAIT);
        var relay = List.of(WAIT, NOTIFY);
        var broadcast = List.of(WAIT, NOTIFY_ALL);
        var senders = List.of(List.<Kind>of(), List.of(NOTIFY), List.of(NOTIFY_ALL),
                List.of(NOTIFY, NOTIFY), List.of(NOTIFY, NOTIFY_ALL), List.of(NOTIFY_ALL, NOTIFY),
                List.of(NOTIFY, WAIT), List.of(NOTIFY_ALL, WAIT),
                List.of(NOTIFY, WAIT, NOTIFY), List.of(NOTIFY_ALL, WAIT, NOTIFY_ALL));
        int total = 0, blocked = 0, states = 0;
        try (var batch = SolverBatch.open()) {
            for (boolean chained : List.of(true, false)) {
                var groups = chained
                        ? List.of(List.of(once), List.of(once, once), List.of(once, once, once),
                                List.of(twice), List.of(twice, once), List.of(once, relay), List.of(once, broadcast))
                        : List.of(List.of(once), List.of(once, once), List.of(relay, once));
                for (var group : groups) for (var sender : senders) {
                    var bodies = new ArrayList<>(group);
                    bodies.add(sender);
                    var oracle = new Oracle(bodies, chained);
                    oracle.search();
                    total++;
                    states += oracle.visited.size();
                    if (!oracle.blockages.isEmpty()) blocked++;
                    verify(oracle, false);
                    verify(oracle, true);
                }
            }
        }
        System.out.printf("Wait-set differential: %d protocols, %d queries, %d blocked protocols, %d states%n",
                total, total * 2, blocked, states);
        assertEquals(100, total);
        assertEquals(76, blocked);
    }
}
