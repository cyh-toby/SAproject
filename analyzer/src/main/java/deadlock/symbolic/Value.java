package deadlock.symbolic;

import deadlock.model.Expr;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static deadlock.model.Expr.*;
import static deadlock.model.Expr.Op.ITE;

/** An int may carry a creation handle on only some incoming paths. */
sealed interface Value {
    record Scalar(Expr number, Expr isHandle) implements Value {}
    record Closure(Expr guard, List<Value> captures) {}
    record Reference(Map<String, Closure> targets) implements Value {}
    enum Invalid implements Value { INSTANCE }

    static Scalar integer(Expr number) {
        return new Scalar(number, ZERO);
    }

    static Value merge(Expr condition, Value left, Value right) {
        if (left == right || condition == ONE) return left;
        if (condition == ZERO) return right;
        if (left instanceof Scalar a && right instanceof Scalar b) {
            return new Scalar(of(ITE, condition, a.number, b.number),
                    of(ITE, condition, a.isHandle, b.isHandle));
        }
        if (left instanceof Reference a && right instanceof Reference b) {
            var targets = new LinkedHashMap<String, Closure>();
            a.targets.forEach((name, c) -> targets.put(name,
                    new Closure(and(condition, c.guard), c.captures)));
            b.targets.forEach((name, c) -> targets.merge(name,
                    new Closure(and(not(condition), c.guard), c.captures), (x, y) -> {
                        var args = new ArrayList<Value>();
                        for (int i = 0; i < x.captures.size(); i++) {
                            args.add(merge(condition, x.captures.get(i), y.captures.get(i)));
                        }
                        return new Closure(or(x.guard, y.guard), List.copyOf(args));
                    }));
            return new Reference(targets);
        }
        // Dead locals can have unrelated types on different branches.
        return Invalid.INSTANCE;
    }
}
