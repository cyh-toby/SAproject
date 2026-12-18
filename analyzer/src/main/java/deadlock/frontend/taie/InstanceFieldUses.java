package deadlock.frontend.taie;

import pascal.taie.ir.IR;
import pascal.taie.ir.exp.ArithmeticExp;
import pascal.taie.ir.exp.InstanceFieldAccess;
import pascal.taie.ir.exp.NegExp;
import pascal.taie.ir.exp.Var;
import pascal.taie.ir.stmt.Binary;
import pascal.taie.ir.stmt.Cast;
import pascal.taie.ir.stmt.Copy;
import pascal.taie.ir.stmt.LoadField;
import pascal.taie.ir.stmt.StoreField;
import pascal.taie.ir.stmt.Unary;

import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The shared pass can omit a published scalar store if no read observes it.
 * Track an actual object and field, across all threads and guarded paths.
 * An observation discovered after an omitted store invalidates the whole
 * expansion, since expansion order says nothing about scheduling order.
 */
final class InstanceFieldUses {
    private final Set<SharedHeap.Field> observed = new HashSet<>();
    private final Set<SharedHeap.Field> omitted = new HashSet<>();
    private final Map<LoadField, Boolean> inert = new IdentityHashMap<>();

    boolean canOmit(SharedHeap.Field cell) {
        if (observed.contains(cell)) return false;
        omitted.add(cell);
        return true;
    }

    boolean readIsConsistent(SharedHeap.Field cell, IR ir, LoadField load) {
        if (!inert.computeIfAbsent(load, l -> bookkeepingOnly(ir, l))) {
            observed.add(cell);
            return !omitted.contains(cell);
        }
        return true;
    }

    // Over-approximate all uses, including loops and reassignments. The only
    // allowed escape is a write back to the very same stable receiver/field.
    // A call, return, branch, divisor, array address or another store fails
    // this proof. Calls computing the RHS and exception checks still execute.
    private static boolean bookkeepingOnly(IR ir, LoadField read) {
        var field = (InstanceFieldAccess) read.getFieldAccess();
        var base = field.getBase();
        Set<Var> values = new HashSet<>();
        values.add(read.getLValue());
        boolean changed;
        do {
            changed = false;
            for (var stmt : ir) {
                if (stmt.getDef().orElse(null) == base) return false;
                if (stmt.getUses().stream().noneMatch(values::contains)) continue;
                if (stmt instanceof StoreField store
                        && store.getFieldAccess() instanceof InstanceFieldAccess target
                        && target.getBase() == base && target.getFieldRef().equals(field.getFieldRef())) {
                    continue;
                }
                if (stmt instanceof Copy copy) {
                    changed |= values.add(copy.getLValue());
                } else if (stmt instanceof Binary binary) {
                    var op = binary.getRValue().getOperator();
                    if (op == ArithmeticExp.Op.DIV || op == ArithmeticExp.Op.REM) return false;
                    changed |= values.add(binary.getLValue());
                } else if (stmt instanceof Unary unary && unary.getRValue() instanceof NegExp) {
                    changed |= values.add(unary.getLValue());
                } else if (stmt instanceof Cast cast && SharedHeap.scalar(cast.getLValue().getType().getName())) {
                    changed |= values.add(cast.getLValue());
                } else return false;
            }
        } while (changed);
        return true;
    }
}
