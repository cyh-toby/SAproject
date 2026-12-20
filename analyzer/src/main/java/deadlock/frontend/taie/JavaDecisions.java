package deadlock.frontend.taie;

import deadlock.model.Expr;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import static deadlock.model.Expr.*;

/**
 * Follow a model of the as yet uncovered inputs. Record the predicate, not the
 * sampled integer, for every choice that can change the local event traces.
 */
class JavaDecisions {
    private final List<Integer> seed;
    private final Map<Expr, Integer> values = new IdentityHashMap<>();
    private Expr guard = ONE;

    JavaDecisions(List<Integer> seed) {
        this.seed = seed;
    }

    Expr guard() {
        return guard;
    }

    Expr takeGuard() {
        Expr result = guard;
        guard = ONE;
        return result;
    }

    boolean matches(Expr condition) {
        return condition.evaluate(seed, values) != 0;
    }

    boolean test(Expr predicate) {
        if (predicate.op() == Op.CONST) return predicate.value() != 0;
        boolean taken = predicate.evaluate(seed, values) != 0;
        guard = and(guard, taken ? predicate : not(predicate));
        return taken;
    }

    void require(Expr predicate, String reason) {
        if (!test(predicate)) throw JavaHeap.unsupported(reason);
    }
}
