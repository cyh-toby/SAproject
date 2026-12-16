package deadlock.smt;

import org.junit.jupiter.api.Test;
import org.sosy_lab.java_smt.SolverContextFactory;
import org.sosy_lab.java_smt.SolverContextFactory.Solvers;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Z3SmokeTest {
    @Test
    void j1BranchGuardsAreMutuallyExclusive() throws Exception {
        try (var context = SolverContextFactory.createSolverContext(Solvers.Z3);
             var prover = context.newProverEnvironment()) {
            var bv = context.getFormulaManager().getBitvectorFormulaManager();
            var x = bv.makeVariable(Integer.SIZE, "x");
            var zero = bv.makeBitvector(Integer.SIZE, 0);

            prover.addConstraint(bv.greaterThan(x, zero, true));
            assertFalse(prover.isUnsat(), "x > 0 must be satisfiable");

            prover.addConstraint(bv.lessOrEquals(x, zero, true));
            assertTrue(prover.isUnsat(), "x > 0 and x <= 0 cannot both hold");
        }
    }
}
