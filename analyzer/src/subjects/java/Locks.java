// L1–L6 and G1–G3. These are bytecode inputs for the analyzer, not executable tests.
public class Locks {
    static void ab(int x) {
        Sync.lock_require(1);
        Sync.lock_require(2);
        Sync.lock_release(2);
        Sync.lock_release(1);
    }

    static void ba(int x) {
        Sync.lock_require(2);
        Sync.lock_require(1);
        Sync.lock_release(1);
        Sync.lock_release(2);
    }

    static void l1Opposite(int x) {
        Sync.thread_create(Locks::ab, x);
        Sync.thread_create(Locks::ba, x);
    }

    static void l2Same(int x) {
        Sync.thread_create(Locks::ab, x);
        Sync.thread_create(Locks::ab, x);
    }

    static void outerAB(int x) {
        Sync.lock_require(3);
        ab(x);
        Sync.lock_release(3);
    }

    static void outerBA(int x) {
        Sync.lock_require(3);
        ba(x);
        Sync.lock_release(3);
    }

    static void l2Outer(int x) {
        Sync.thread_create(Locks::outerAB, x);
        Sync.thread_create(Locks::outerBA, x);
    }

    static void positiveAB(int x) {
        if (x > 0) ab(x);
    }

    static void nonPositiveBA(int x) {
        if (x <= 0) ba(x);
    }

    static void belowTenBA(int x) {
        if (x < 10) ba(x);
    }

    static void l3Disjoint(int x) {
        Sync.thread_create(Locks::positiveAB, x);
        Sync.thread_create(Locks::nonPositiveBA, x);
    }

    static void l3Overlap(int x) {
        Sync.thread_create(Locks::positiveAB, x);
        Sync.thread_create(Locks::belowTenBA, x);
    }

    static void l4Self(int x) {
        Sync.lock_require(x);
        Sync.lock_require(x);
        Sync.lock_release(x);
        Sync.lock_release(x);
    }

    static void l4Reacquire(int x) {
        Sync.lock_require(x);
        Sync.lock_release(x);
        Sync.lock_require(x);
        Sync.lock_release(x);
    }

    static void passAFirst(int x) {
        Sync.lock_require(1);
        Sync.lock_release(1);
        ba(x);
    }

    static void l5PriorLock(int x) {
        Sync.lock_require(1);
        Sync.thread_create(Locks::passAFirst, x);
        Sync.lock_require(2);
        Sync.lock_release(2);
        Sync.lock_release(1);
    }

    static void l5NoPriorLock(int x) {
        Sync.lock_require(1);
        Sync.thread_create(Locks::ba, x);
        Sync.lock_require(2);
        Sync.lock_release(2);
        Sync.lock_release(1);
    }

    static void l6ReleaseFirst(int x) {
        Sync.thread_create(Locks::ba, x);
        Sync.lock_require(1);
        Sync.lock_release(1);
        Sync.lock_require(2);
        Sync.lock_release(2);
    }

    static void l6ReleaseLater(int x) {
        Sync.thread_create(Locks::ba, x);
        Sync.lock_require(1);
        Sync.lock_require(2);
        Sync.lock_release(1);
        Sync.lock_release(2);
    }

    static void g1Exclusive(int x) {
        if (x > 0) Sync.thread_create(Locks::ab, x);
        else Sync.thread_create(Locks::ba, x);
    }

    static void positiveBA(int x) {
        if (x > 0) ba(x);
    }

    static void g2Skip(int x) {
        Sync.thread_create(Locks::positiveBA, x);
        Sync.lock_require(1);
        if (x <= 0) {
            Sync.lock_require(3);
            Sync.lock_release(3);
        }
        Sync.lock_require(2);
        Sync.lock_release(2);
        Sync.lock_release(1);
    }

    static void g2Release(int x) {
        Sync.thread_create(Locks::positiveBA, x);
        Sync.lock_require(1);
        if (x > 0) Sync.lock_release(1);
        Sync.lock_require(2);
        Sync.lock_release(2);
        if (x <= 0) Sync.lock_release(1);
    }

    static void unrelated(int x) {
        Sync.lock_require(3);
        Sync.lock_release(3);
    }

    static void g3Partial(int x) {
        Sync.thread_create(Locks::unrelated, x);
        Sync.thread_create(Locks::ab, x);
        Sync.thread_create(Locks::ba, x);
    }
}
