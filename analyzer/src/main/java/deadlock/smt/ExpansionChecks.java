package deadlock.smt;

import deadlock.model.Expr;
import deadlock.model.Program;
import org.sosy_lab.common.ShutdownNotifier;
import org.sosy_lab.java_smt.api.ProverEnvironment;
import org.sosy_lab.java_smt.api.SolverException;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;

/** Optional incremental pruning of costly symbolic reference-array choices. */
final class ExpansionChecks implements Program.ExpansionCheck {
    private final JavaInts ints;
    private final int arity;
    private final ProverEnvironment prover;
    private final ShutdownNotifier shutdown;
    private int queries;
    long solverNanos;
    private int waitDepth = 1;

    @Override public int waitDepth() { return waitDepth; }

    void deepenWaits() {
        waitDepth = Math.multiplyExact(waitDepth, 2);
    }

    ExpansionChecks(JavaInts ints, int arity, ProverEnvironment prover, ShutdownNotifier shutdown) {
        this.ints = ints;
        this.arity = arity;
        this.prover = prover;
        this.shutdown = shutdown;
    }

    @Override public void run() {
        if (shutdown.shouldShutdown()) throw new IllegalStateException("Shared analysis timed out");
    }

    @Override public boolean possible(Expr guard) {
        if (guard.op() == Expr.Op.CONST) return guard.value() != 0;
        // This is a pruning budget, not an exploration bound. After it is
        // exhausted all remaining paths go into the full formula as usual.
        if (queries >= 512 || !entryOnly(guard)) return true;
        queries++;
        long start = System.nanoTime();
        try {
            prover.push(ints.guard(guard));
            try {
                return !prover.isUnsat();
            } finally {
                prover.pop();
            }
        } catch (SolverException | InterruptedException e) {
            throw new IllegalStateException("Reference guard query failed", e);
        } finally {
            solverNanos += System.nanoTime() - start;
        }
    }

    private boolean entryOnly(Expr guard) {
        // Memory is not encoded until after the slice. Never guess a shared
        // read to select a monitor, even if its initial value is known.
        var work = new ArrayDeque<Expr>();
        var seen = Collections.newSetFromMap(new IdentityHashMap<Expr, Boolean>());
        work.push(guard);
        while (!work.isEmpty()) {
            run();
            var expr = work.pop();
            if (!seen.add(expr)) continue;
            if (expr.op() == Expr.Op.INPUT && expr.value() >= arity) return false;
            work.addAll(expr.args());
        }
        return true;
    }
}
