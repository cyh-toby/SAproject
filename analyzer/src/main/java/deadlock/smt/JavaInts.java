package deadlock.smt;

import deadlock.model.Event;
import deadlock.model.EventGraph.Input;
import deadlock.model.Expr;
import deadlock.model.SharedGraph;
import org.sosy_lab.common.ShutdownNotifier;
import org.sosy_lab.java_smt.api.BitvectorFormula;
import org.sosy_lab.java_smt.api.BitvectorFormulaManager;
import org.sosy_lab.java_smt.api.BooleanFormula;
import org.sosy_lab.java_smt.api.BooleanFormulaManager;
import org.sosy_lab.java_smt.api.FormulaManager;
import org.sosy_lab.java_smt.api.Model;
import org.sosy_lab.java_smt.api.ProverEnvironment;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/** One shared 32-bit input vector and expression DAG for all thread instances. */
final class JavaInts {
    private final FormulaManager formulas;
    private final ShutdownNotifier shutdown;
    private final BitvectorFormulaManager bv;
    private final BooleanFormulaManager bool;
    private final List<BitvectorFormula> inputs = new ArrayList<>();
    private final Map<Expr, BitvectorFormula> cache = new IdentityHashMap<>();
    private final Map<Expr, BooleanFormula> predicates = new IdentityHashMap<>();
    private final BitvectorFormula zero;
    private final BitvectorFormula one;

    JavaInts(FormulaManager formulas, ProverEnvironment prover, ShutdownNotifier shutdown,
             List<Input> parameters, Map<Integer, Integer> fixed) throws InterruptedException {
        this.formulas = formulas;
        this.shutdown = shutdown;
        bv = formulas.getBitvectorFormulaManager();
        bool = formulas.getBooleanFormulaManager();
        zero = number(0);
        one = number(1);
        for (Input parameter : parameters) {
            var value = bv.makeVariable(Integer.SIZE, "input_" + inputs.size());
            inputs.add(value);
            if (parameter.bool()) {
                prover.addConstraint(bool.or(bv.equal(value, zero), bv.equal(value, one)));
            }
        }
        for (var entry : fixed.entrySet()) {
            var index = entry.getKey();
            int value = entry.getValue();
            if (index < 0 || index >= inputs.size()
                    || (parameters.get(index).bool() && value != 0 && value != 1)) {
                throw new IllegalArgumentException("Invalid fixed input " + entry);
            }
            prover.addConstraint(bv.equal(inputs.get(index), number(value)));
        }
    }

    void dropReads(int arity) {
        inputs.subList(arity, inputs.size()).clear();
        cache.clear();
        predicates.clear();
    }

    void reserveReads(SharedGraph compiled) throws InterruptedException {
        int base = inputs.size();
        // Substitute zero for holes left by slicing. No retained expression
        // can depend on those slots, so do not create symbols for them.
        inputs.addAll(Collections.nCopies(compiled.readSlots(), zero));
        for (var e : compiled.graph().events()) {
            if (e.kind() != Event.Kind.READ) continue;
            shutdown.shutdownIfNecessary();
            int slot = e.arg().value();
            inputs.set(slot, bv.makeVariable(Integer.SIZE, "read_" + (slot - base)));
        }
    }

    List<Integer> decode(Model model) {
        // An unconstrained parameter may have no assignment in Z3's partial model.
        return inputs.stream().map(x -> x == zero ? null : model.evaluate(x))
                .map(n -> n == null ? 0 : n.intValue()).toList();
    }

    boolean holds(Model model, BooleanFormula condition) {
        Boolean result = model.evaluate(condition);
        if (result != null) return result;
        // For example, two mutually exclusive frontiers may cover every input. Complete
        // the missing variables exactly as in decode() before selecting either site.
        var defaults = new HashMap<BitvectorFormula, BitvectorFormula>();
        for (var input : inputs) {
            if (input != zero && model.evaluate(input) == null) defaults.put(input, zero);
        }
        return model.evaluate(formulas.substitute(condition, defaults));
    }

    // For merged paths keep unions and intersections in Boolean logic. Avoid
    // turning a large disjunction of predicates into a chain of 32-bit ITEs.
    BooleanFormula guard(Expr expr) throws InterruptedException {
        if (predicates.containsKey(expr)) return predicates.get(expr);
        var work = new ArrayDeque<Expr>();
        work.push(expr);
        while (!work.isEmpty()) {
            shutdown.shutdownIfNecessary();
            var node = work.pop();
            if (predicates.containsKey(node)) continue;
            var op = node.op();
            if (op != Expr.Op.LAND && op != Expr.Op.LOR && op != Expr.Op.NOT) {
                var test = switch (op) {
                    case CONST -> bool.makeBoolean(node.value() != 0);
                    case EQ, NE, LT, LE, GT, GE -> compare(op, encode(node.args().get(0)), encode(node.args().get(1)));
                    default -> bool.not(bv.equal(encode(node), zero));
                };
                predicates.put(node, test);
                continue;
            }
            var left = node.args().get(0);
            var right = op == Expr.Op.NOT ? left : node.args().get(1);
            var a = predicates.get(left);
            var b = predicates.get(right);
            if (a == null || b == null) {
                work.push(node);
                work.push(a == null ? left : right);
            } else {
                predicates.put(node, op == Expr.Op.NOT ? bool.not(a)
                        : op == Expr.Op.LAND ? bool.and(a, b) : bool.or(a, b));
            }
        }
        return predicates.get(expr);
    }

    private BooleanFormula compare(Expr.Op op, BitvectorFormula a, BitvectorFormula b) {
        return switch (op) {
            case EQ -> bv.equal(a, b);
            case NE -> bool.not(bv.equal(a, b));
            case LT -> bv.lessThan(a, b, true);
            case LE -> bv.lessOrEquals(a, b, true);
            case GT -> bv.greaterThan(a, b, true);
            case GE -> bv.greaterOrEquals(a, b, true);
            default -> throw new IllegalArgumentException("Expected comparison: " + op);
        };
    }

    BooleanFormula equal(Expr a, Expr b) throws InterruptedException {
        if (a == b) return bool.makeTrue();
        if (a.op() == Expr.Op.CONST && b.op() == Expr.Op.CONST) {
            return bool.makeBoolean(a.value() == b.value());
        }
        return bv.equal(encode(a), encode(b));
    }

    private BitvectorFormula number(int value) {
        return bv.makeBitvector(Integer.SIZE, value);
    }

    private BitvectorFormula flag(BooleanFormula condition) {
        return bool.ifThenElse(condition, one, zero);
    }

    private BitvectorFormula encode(Expr root) throws InterruptedException {
        // Guard chains can be much deeper than the JVM stack.
        if (cache.containsKey(root)) return cache.get(root);
        var work = new ArrayDeque<Expr>();
        work.push(root);
        while (!work.isEmpty()) {
            shutdown.shutdownIfNecessary();
            var expr = work.pop();
            if (cache.containsKey(expr)) continue;
            boolean ready = true;
            for (var child : expr.args()) {
                if (!cache.containsKey(child)) {
                    if (ready) work.push(expr);
                    work.push(child);
                    ready = false;
                }
            }
            if (ready) cache.put(expr, translate(expr));
        }
        return cache.get(root);
    }

    private BitvectorFormula translate(Expr expr) {
        var args = expr.args();
        var a = args.isEmpty() ? null : cache.get(args.get(0));
        var b = args.size() < 2 ? null : cache.get(args.get(1));
        return switch (expr.op()) {
            case CONST -> number(expr.value());
            case INPUT -> inputs.get(expr.value());
            case ADD -> bv.add(a, b);
            case SUB -> bv.subtract(a, b);
            case MUL -> bv.multiply(a, b);
            // The expander emits a guarded CUT at the division site for a zero divisor.
            case DIV -> bv.divide(a, b, true);
            case REM -> bv.remainder(a, b, true);
            case NEG -> bv.negate(a);
            case AND, LAND -> bv.and(a, b);
            case OR, LOR -> bv.or(a, b);
            case XOR -> bv.xor(a, b);
            case SHL -> bv.shiftLeft(a, bv.and(b, number(31)));
            case SHR, USHR -> bv.shiftRight(a, bv.and(b, number(31)), expr.op() == Expr.Op.SHR);
            case I2B -> bv.extend(bv.extract(a, 7, 0), 24, true);
            case I2C, I2S -> bv.extend(bv.extract(a, 15, 0), 16, expr.op() == Expr.Op.I2S);
            case EQ, NE, LT, LE, GT, GE -> flag(compare(expr.op(), a, b));
            case NOT -> flag(bv.equal(a, zero));
            case ITE -> bool.ifThenElse(bv.equal(a, zero), cache.get(args.get(2)), b);
        };
    }
}
