/** Regression inputs for join ordering, bounds, symbolic values and coverage. */
public class Scenarios {
    static int shared;

    static void joinAfterRelease(int x) {
        Sync.lock_require(1);
        int t = Sync.thread_create(Demo::worker, x);
        Sync.lock_release(1);
        Sync.thread_join(t);
    }

    static void pair(int a, int b) {
        Sync.lock_require(a);
        Sync.lock_require(b);
        Sync.lock_release(b);
        Sync.lock_release(a);
    }

    static void ab(int x) { pair(1, 2); }
    static void ba(int x) { pair(2, 1); }

    static void serialize(int x) {
        int first = Sync.thread_create(Scenarios::ab, x);
        if (x != 0) Sync.thread_join(first);
        Sync.thread_create(Scenarios::ba, x);
    }

    static void self(int lock) {
        Sync.lock_require(lock);
        Sync.lock_require(lock);
    }

    static int count(int n) {
        int result = 0;
        for (int i = 0; i < n; i++) result++;
        return result;
    }

    static void afterLoop(int n) {
        int id = count(n);
        Sync.lock_require(1);
        Sync.lock_release(1);
    }

    static void combined(int n) {
        int id = count(3);
        Sync.lock_require(1);
        int child = Sync.thread_create(Scenarios::afterLoop, n);
        Sync.thread_join(child);
        Sync.lock_release(1);
    }

    static void sequential(int n) {
        int a = count(2);
        int b = count(n);
        if (a == 2 && b == n) self(1);
    }

    static void nested(int n) {
        int k = 0;
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < n; j++) k++;
        }
        if (k == 2) self(1);
    }

    static void f4(int n) {
        if (n == 0) {
            Sync.lock_require(1);
            Sync.lock_require(1);
        } else {
            self(1);
        }
    }
    static void f3(int n) { f4(n); }
    static void f2(int n) { f3(n); }
    static void f1(int n) { f2(n); }
    static void depth(int n) { f1(n); }

    static int increment(int n) { return n + 1; }
    static void repeated(int n) {
        int a = increment(n);
        int b = increment(a);
        int c = increment(b);
        int d = increment(c);
        int e = increment(d);
        if (e == n + 5) self(e);
    }

    static void cutWhileHolding(int n) {
        Sync.lock_require(1);
        Sync.thread_create(Demo::worker, 1);
        if (n == 1) Sync.thread_create(Scenarios::self, 7);
        count(5);
        Sync.lock_release(1);
    }

    static void tree(int n) {
        if (n > 0) Sync.thread_create(Scenarios::tree, n - 1);
        else self(7);
    }

    static void createTwice(int x) {
        for (int i = 0; i < 2; i++) {
            Sync.thread_create(Scenarios::chooseOrder, i);
        }
    }
    static void chooseOrder(int x) {
        if (x == 0) ab(x); else ba(x);
    }

    static void exclusive(int x) {
        if (x == 1) Sync.thread_create(Scenarios::ab, x);
        else Sync.thread_create(Scenarios::ba, x);
    }

    static void unreachableCreation(int x) {
        if (x > 0 && x < 0) Sync.thread_create(Scenarios::ab, x);
        Sync.thread_create(Scenarios::self, x);
    }

    static void mutable(int x) {
        if (shared > x) self(1);
    }
    static void unsupportedAfterRing(int x) {
        self(x);
        shared = x;
    }

    static void invalidJoin(int x) { Sync.thread_join(x); }
    static void invalidRelease(int x) { Sync.lock_release(x); }
    static void exitsHolding(int x) {
        Sync.lock_require(1);
        Sync.thread_create(Demo::worker, 1);
    }

    static void guardedHandle(int x) {
        Sync.lock_require(1);
        int child;
        if (x > 0) child = Sync.thread_create(Demo::worker, x);
        else child = Sync.thread_create(Demo::worker, -1);
        Sync.thread_join(child);
        Sync.lock_release(1);
    }

    static void capture(int x) {
        Sync.lock_require(x);
        int child = Sync.thread_create(y -> Sync.lock_require(x + y), 0);
        Sync.thread_join(child);
    }

    static void alias(int x) {
        int a = x > 0 ? 1 : 2;
        int b = x > 0 ? 2 : 1;
        pair(a, b);
    }

    static void overflow(int x) {
        if (x + 1 < x) self(x);
    }

    static void division(int x) {
        if (x != 0 && 11 / x == -3 && 11 % x == 2) self(x);
    }

    static void divideByZero(int x) {
        int k = 1 / x;
        if (k == 42) self(k);
    }

    static void shortCircuit(int x) {
        int k = 3;
        if (x != 0 && 4 / x > 0) k = 4;
        if (x == 0) self(k);
    }

    static void breaking(int x) {
        for (int i = 0; i < 10; i++) {
            if (i < x) continue;
            if (i == x) break;
        }
        self(1);
    }

    static void postTest(int x) {
        int i = 0;
        do { i++; } while (i < x);
        self(1);
    }

    static void shortLoop(int x) {
        int i = 0;
        while (i < 10 && (i < 4 || x > 0)) i++;
        self(1);
    }

    static void afterManyExits(int n) {
        int x = count(n);
        Sync.thread_create(Scenarios::onlyFour, x);
    }
    static void onlyFour(int x) {
        if (x == 4) self(x);
    }

    static void recurse(int x) {
        if (x > 0) recurse(x - 1);
        else {
            Sync.lock_require(42);
            Sync.lock_require(42);
        }
    }

    static void selectEntry(int x) {
        Sync.Target target = x > 0 ? Demo::worker : Scenarios::self;
        int id = Sync.thread_create(target, x);
        Sync.thread_join(id);
    }

    static void multi(boolean enabled, int x) {
        if (enabled && x == Integer.MIN_VALUE) self(x);
    }

    static void oneBadBranch(int x) {
        if (x < 0) shared = x;
        if (x > 0) self(x);
    }

    static void nextLock(int id) {
        pair(id, id == 3 ? 1 : id + 1);
    }

    static void ringWithTail(int x) {
        int t = Sync.thread_create(Scenarios::nextLock, 1);
        Sync.thread_create(Scenarios::nextLock, 2);
        Sync.thread_create(Scenarios::nextLock, 3);
        Sync.thread_join(t);
    }

    static void passHandle(int x) {
        Sync.lock_require(1);
        int t = Sync.thread_create(Demo::worker, x);
        int u = Sync.thread_create(Scenarios::waitFor, t);
        Sync.thread_join(u);
        Sync.lock_release(1);
    }
    static void waitFor(int t) { Sync.thread_join(t); }
}
