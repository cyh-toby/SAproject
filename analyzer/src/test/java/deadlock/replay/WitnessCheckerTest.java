package deadlock.replay;

import deadlock.model.Bounds;
import deadlock.model.Candidate;
import deadlock.model.Candidate.Step;
import deadlock.model.Event.Kind;
import deadlock.model.Program;
import deadlock.model.Program.Insn;
import deadlock.model.Program.Method;
import deadlock.model.Program.Op;
import deadlock.model.Program.Param;
import deadlock.model.SourceSite;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static deadlock.model.Bounds.DEFAULT;
import static deadlock.model.Event.Kind.*;
import static org.junit.jupiter.api.Assertions.*;

class WitnessCheckerTest {
    private static final List<Step> PREFIX = List.of(
            step(0, REQUIRE, "main", 1, 7), step(0, CREATE, "main", 3, 4));
    private static final Step JOIN_CHILD = step(0, JOIN, "main", 4, 4);
    private static final Step WAIT_LOCK = step(4, REQUIRE, "worker", 2, 7);
    private static final List<Step> CYCLE = List.of(JOIN_CHILD, WAIT_LOCK);

    private static Step step(int tid, Kind kind, String method, int index, int arg) {
        return new Step(tid, kind, new SourceSite(method, index, -1, List.of(), 0), arg);
    }

    // J1 with a captured lock number, a boolean input and a non-contiguous child id.
    static Program mixed(Op workerOp, int joinSlot) {
        var flag = new Param(0, "flag", true);
        var main = new Method("main", List.of(flag), List.of(
                new Insn(0, -1, Op.CONST, 1, List.of(), 7, null, 1, -1),
                new Insn(1, -1, Op.REQUIRE, -1, List.of(1), 0, null, 2, -1),
                new Insn(2, -1, Op.REF, 2, List.of(1), 0, "worker", 3, -1),
                new Insn(3, -1, Op.CREATE, 3, List.of(2, 0), 0, null, 4, -1),
                new Insn(4, -1, Op.JOIN, -1, List.of(joinSlot), 0, null, 5, -1),
                new Insn(5, -1, Op.RELEASE, -1, List.of(1), 0, null, 6, -1),
                new Insn(6, -1, Op.RETURN, -1, List.of(), 0, null, -1, -1)));
        var worker = new Method("worker",
                List.of(new Param(0, "lock", false), new Param(1, "flag", true)), List.of(
                new Insn(0, -1, Op.CONST, 2, List.of(), 0, null, 1, -1),
                new Insn(1, -1, Op.IF_EQ, -1, List.of(1, 2), 0, null, 2, 4),
                new Insn(2, -1, workerOp, -1, List.of(0), 0, null, 3, -1),
                new Insn(3, -1, Op.RELEASE, -1, List.of(0), 0, null, 4, -1),
                new Insn(4, -1, Op.RETURN, -1, List.of(), 0, null, -1, -1)));
        return new Program("main", Map.of("main", main, "worker", worker));
    }

    @Test
    void replaysTheBranchAndReportsTheExactAcquisition() {
        var program = mixed(Op.REQUIRE, 3);
        var waits = WitnessChecker.check(program, DEFAULT, new Candidate(List.of(1), PREFIX, CYCLE));
        assertEquals(List.of(new WitnessChecker.Wait(JOIN_CHILD, 4, null),
                new WitnessChecker.Wait(WAIT_LOCK, 0, PREFIX.get(0))), waits);
        for (int wrongInput : List.of(0, 2)) {
            assertThrows(IllegalArgumentException.class, () -> WitnessChecker.check(program,
                    DEFAULT, new Candidate(List.of(wrongInput), PREFIX, CYCLE)));
        }
    }

    @Test
    void rejectsBrokenCyclesImpossiblePrefixesAndForgedHandles() {
        var program = mixed(Op.REQUIRE, 3);
        var inputs = List.of(1);
        for (var invalid : List.of(
                new Candidate(inputs, PREFIX, List.of()),
                new Candidate(inputs, PREFIX, List.of(JOIN_CHILD)),
                new Candidate(inputs, PREFIX, List.of(JOIN_CHILD, WAIT_LOCK, JOIN_CHILD, WAIT_LOCK)),
                new Candidate(inputs, List.of(WAIT_LOCK), CYCLE),
                new Candidate(inputs, List.of(PREFIX.get(0), PREFIX.get(1), JOIN_CHILD), CYCLE),
                new Candidate(inputs, List.of(PREFIX.get(0), PREFIX.get(1), WAIT_LOCK), CYCLE))) {
            assertThrows(IllegalArgumentException.class, () -> WitnessChecker.check(program, DEFAULT, invalid));
        }
        // Actual child is T7. Passing the plain integer 7 to JOIN must still fail.
        var forged = new Candidate(inputs, List.of(PREFIX.get(0), step(0, CREATE, "main", 3, 7)),
                List.of(step(0, JOIN, "main", 4, 7), step(7, REQUIRE, "worker", 2, 7)));
        assertThrows(IllegalArgumentException.class,
                () -> WitnessChecker.check(mixed(Op.REQUIRE, 1), DEFAULT, forged));
    }

    @Test
    void rejectsReleasingAnotherThreadsLock() {
        var steps = List.of(PREFIX.get(0), PREFIX.get(1), step(4, RELEASE, "worker", 2, 7));
        var error = assertThrows(IllegalArgumentException.class, () -> WitnessChecker.check(
                mixed(Op.RELEASE, 3), DEFAULT, new Candidate(List.of(1), steps, CYCLE)));
        assertTrue(error.getMessage().contains("non-owner"));
    }

    @Test
    void recomputesCallContextsLoopCountAndOverflow() {
        var param = new Param(0, "x", false);
        var main = new Method("main", List.of(param), List.of(
                new Insn(0, -1, Op.CALL, 1, List.of(0), 0, "inc", 1, -1),
                new Insn(1, -1, Op.REQUIRE, -1, List.of(1), 0, null, 2, -1),
                new Insn(2, -1, Op.CALL, 2, List.of(0), 0, "inc", 3, -1),
                new Insn(3, -1, Op.REQUIRE, -1, List.of(2), 0, null, 4, -1),
                new Insn(4, -1, Op.RETURN, -1, List.of(), 0, null, -1, -1)));
        var inc = new Method("inc", List.of(param), List.of(
                new Insn(0, -1, Op.ITER, -1, List.of(), 0, null, 1, -1),
                new Insn(1, -1, Op.CONST, 1, List.of(), 1, null, 2, -1),
                new Insn(2, -1, Op.ADD, 2, List.of(0, 1), 0, null, 3, -1),
                new Insn(3, -1, Op.RETURN, -1, List.of(2), 0, null, -1, -1)));
        var program = new Program("main", Map.of("main", main, "inc", inc));
        var acquired = new Step(0, REQUIRE, new SourceSite("main", 1, -1, List.of(), 1), Integer.MIN_VALUE);
        var request = new Step(0, REQUIRE, new SourceSite("main", 3, -1, List.of(), 2), Integer.MIN_VALUE);
        var steps = List.of(new Step(0, ITER, new SourceSite("inc", 0, -1, List.of(0), 0), 0),
                acquired, new Step(0, ITER, new SourceSite("inc", 0, -1, List.of(2), 1), 0));
        var candidate = new Candidate(List.of(Integer.MAX_VALUE), steps, List.of(request));
        assertEquals(List.of(new WitnessChecker.Wait(request, 0, acquired)),
                WitnessChecker.check(program, new Bounds(1, 2, 0, 1), candidate));
        for (var bound : List.of(new Bounds(0, 2, 0, 1), new Bounds(1, 1, 0, 1))) {
            assertThrows(IllegalArgumentException.class, () -> WitnessChecker.check(program, bound, candidate));
        }
    }
}
