package pku;

import org.sosy_lab.java_smt.SolverContextFactory;
import org.sosy_lab.java_smt.SolverContextFactory.Solvers;
import org.sosy_lab.java_smt.api.NumeralFormula.IntegerFormula;
import org.sosy_lab.java_smt.api.SolverContext.ProverOptions;

public class SmtExample {
    public static void main(String[] args) throws Exception {
        try (var context = SolverContextFactory.createSolverContext(Solvers.Z3)) {
            var integers = context.getFormulaManager().getIntegerFormulaManager();
            var x = integers.makeVariable("entry_x");
            var d = integers.makeVariable("entry_d");
            try (var prover = context.newProverEnvironment(ProverOptions.GENERATE_MODELS)) {
                for (var v : new IntegerFormula[]{x, d}) {
                    prover.addConstraint(integers.greaterOrEquals(v, integers.makeNumber(-10000)));
                    prover.addConstraint(integers.lessOrEquals(v, integers.makeNumber(10000)));
                }
                prover.push(integers.greaterThan(x, integers.makeNumber(0)));
                prover.addConstraint(integers.lessThan(d, x));
                if (!prover.isUnsat()) {
                    try (var model = prover.getModel()) {
                        System.out.println("1: " + model.evaluate(x) + " " + model.evaluate(d));
                    }
                }
                prover.pop();
                prover.push(integers.lessThan(d, x));
                prover.addConstraint(integers.greaterOrEquals(d, x));
                if (prover.isUnsat()) {
                    System.out.println("2: unreachable");
                }
            }
        }
    }
}
