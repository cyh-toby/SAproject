package deadlock.frontend.taie;

import deadlock.model.Expr;

/** Keep the normal continuation and record a guarded cut for the exceptional one. */
@FunctionalInterface
interface JavaDecisions {
    void require(Expr condition, String reason);
}
