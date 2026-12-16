/** Teaching examples and new controls. See benchmarks/README.md for assumptions. */
public final class ProtocolModels {
    // SEI CERT LCK07-J: two transfers between distinct accounts 7 and 11.
    private static void transfer(int from, int to) {
        Sync.lock_require(from);
        Sync.lock_require(to);
        Sync.lock_release(to);
        Sync.lock_release(from);
    }

    private static void byDirection(int from) { transfer(from, 18 - from); }

    private static void byId(int from) {
        int to = 18 - from;
        if (from < to) transfer(from, to);
        else transfer(to, from);
    }

    static void directional(int unused) {
        Sync.thread_create(ProtocolModels::byDirection, 7);
        Sync.thread_create(ProtocolModels::byDirection, 11);
    }

    static void sorted(int unused) {
        Sync.thread_create(ProtocolModels::byId, 7);
        Sync.thread_create(ProtocolModels::byId, 11);
    }

    private static void underOneLock(int unused) {
        Sync.lock_require(100);
        Sync.lock_release(100);
    }

    static void oneLock(int unused) {
        Sync.thread_create(ProtocolModels::underOneLock, 7);
        Sync.thread_create(ProtocolModels::underOneLock, 11);
    }

    // A fixed, immutable three-request snapshot. Keep each lock until recursion returns.
    private static void visit(int i, int step) {
        Sync.lock_require(i);
        int next = i + step;
        if (next >= 0 && next < 3) visit(next, step);
        Sync.lock_release(i);
    }

    private static void scan(int start) { visit(start, start == 0 ? 1 : -1); }

    static void reverseScan(int unused) {
        Sync.thread_create(ProtocolModels::scan, 0);
        Sync.thread_create(ProtocolModels::scan, 2);
    }

    static void sameScan(int unused) {
        Sync.thread_create(ProtocolModels::scan, 0);
        Sync.thread_create(ProtocolModels::scan, 0);
    }

    // New controls: overlapping phases, partial orders and conditional resource identities.
    static void afterUnlock(int unused) {
        Sync.lock_require(100);
        int worker = Sync.thread_create(ProtocolModels::underOneLock, 0);
        Sync.lock_release(100);
        Sync.thread_join(worker);
    }

    static void missingSeat(int unused) {
        Sync.thread_create(i -> transfer(i, i + 1), 0);
        Sync.thread_create(i -> transfer(i, i + 1), 1);
        Sync.thread_create(i -> transfer(i, i + 1), 3);
        Sync.thread_create(i -> transfer(i, i + 1), 4);
        Sync.thread_create(i -> transfer(i, 0), 5);
    }

    private static void waitFor(int handle) { Sync.thread_join(handle); }
    static void relay(int x) {
        Sync.lock_require(100);
        int pending = Sync.thread_create(ProtocolModels::underOneLock, 0);
        int first = Sync.thread_create(ProtocolModels::waitFor, pending);
        int second = Sync.thread_create(ProtocolModels::waitFor, first);
        if (x <= 0) Sync.lock_release(100);
        Sync.thread_join(second);
        if (x > 0) Sync.lock_release(100);
    }

    private static int bucket(int key) { return key & 7; }
    private static void striped(int key) {
        int first = bucket(key);
        int second = bucket(key + 4);
        transfer(first, second);
    }

    static void stripes(int x) {
        Sync.thread_create(ProtocolModels::striped, x);
        Sync.thread_create(ProtocolModels::striped, 7);
    }

    static void neighbors(int x) {
        Sync.thread_create(ProtocolModels::striped, x);
        Sync.thread_create(ProtocolModels::striped, x + 1);
    }

    private static void releaseEarly(int lock) {
        Sync.lock_require(lock);
        Sync.lock_release(lock);
        Sync.lock_require(1 - lock);
        Sync.lock_release(1 - lock);
    }

    static void switched(int x) {
        Sync.Target left = x == 42 ? ProtocolModels::inverted : ProtocolModels::releaseEarly;
        Sync.Target right = x == 42 ? ProtocolModels::inverted : ProtocolModels::releaseEarly;
        Sync.thread_create(left, 0);
        Sync.thread_create(right, 1);
    }

    static void incompatible(int x) {
        Sync.Target left = x == 42 ? ProtocolModels::inverted : ProtocolModels::releaseEarly;
        Sync.Target right = x != 42 ? ProtocolModels::inverted : ProtocolModels::releaseEarly;
        Sync.thread_create(left, 0);
        Sync.thread_create(right, 1);
    }

    private static void inverted(int first) { transfer(first, 1 - first); }
}
