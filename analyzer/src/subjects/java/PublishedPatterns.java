/**
 * Independent Sync models of published synchronization patterns.
 * See benchmarks/README.md for exact revisions, removed features and labels.
 * This file does not execute any upstream code.
 */
public final class PublishedPatterns {
    private static void touch(int resource) {
        Sync.lock_require(resource);
        Sync.lock_release(resource);
    }

    private static void ordered(int first, int second) {
        Sync.lock_require(first);
        Sync.lock_require(second);
        Sync.lock_release(second);
        Sync.lock_release(first);
    }

    private static void forward(int unused) { ordered(1, 2); }
    private static void reverse(int unused) { ordered(2, 1); }

    static void classic(int unused) {
        Sync.thread_create(PublishedPatterns::forward, 0);
        Sync.thread_create(PublishedPatterns::reverse, 0);
    }

    // The inner acquisition happens across a call, with the caller's lock still live.
    private static void chordA(int unused) {
        Sync.lock_require(1);
        touch(2);
        Sync.lock_release(1);
    }

    private static void chordB(int unused) {
        Sync.lock_require(2);
        touch(1);
        Sync.lock_release(2);
    }

    static void chord(int unused) {
        Sync.thread_create(PublishedPatterns::chordA, 0);
        Sync.thread_create(PublishedPatterns::chordB, 0);
    }

    static void arrayJoin(int unused) {
        int handle = Sync.thread_create(PublishedPatterns::touch, 1);
        Sync.lock_require(1);
        Sync.thread_join(handle);
        Sync.lock_release(1);
    }

    private static void launchBoth() {
        for (int i = 0; i < 2; ++i) {
            Sync.Target body = i == 0 ? PublishedPatterns::reverse : PublishedPatterns::forward;
            Sync.thread_create(body, 0);
        }
    }

    static void arrayLoop(int unused) { launchBoth(); }

    // Fresh nodes have ids 2 and above. Id 1 is a separate endpoint for the open control.
    private static void connect(int n, int previous, int end) {
        if (n == 0) {
            ordered(previous, end);
            return;
        }
        int fresh = n + 1;
        Sync.thread_create(p -> ordered(p, fresh), previous);
        connect(n - 1, fresh, end);
    }

    // n=0 would acquire the same Java monitor twice. Keep the two verified sizes.
    static void network(int n) {
        if (n >= 1 && n <= 2) connect(n, 0, 0);
    }
    static void openNetwork(int n) {
        if (n >= 1 && n <= 2) connect(n, 0, 1);
    }

    private static void seat(int first, int second) {
        Sync.thread_create(f -> ordered(f, second), first);
    }

    // One round is sufficient to witness the ring in Philosophers3.
    static void threeForks(int unused) {
        seat(2, 0);
        seat(0, 1);
        seat(1, 2);
    }

    // ThreadCrazyness.m4: the parent has *both* locks before the child exists.
    static void startInside(int unused) {
        Sync.lock_require(1);
        Sync.lock_require(2);
        Sync.thread_create(PublishedPatterns::reverse, 0);
        Sync.lock_release(2);
        Sync.lock_release(1);
    }

    static void lockJoin(int unused) {
        Sync.lock_require(1);
        int handle = Sync.thread_create(PublishedPatterns::touch, 1);
        Sync.thread_join(handle);
        Sync.lock_release(1);
    }

    private static void classSection(int resource) {
        // The class monitor is distinct from both objects.
        ordered(0, resource);
    }

    static void classLock(int unused) {
        Sync.thread_create(PublishedPatterns::classSection, 1);
        Sync.lock_require(1);
        classSection(2);
        Sync.lock_release(1);
    }

    private static void guardedPair(int first) {
        Sync.lock_require(0);
        ordered(first, 3 - first);
        Sync.lock_release(0);
    }

    static void guard(int unused) {
        Sync.thread_create(PublishedPatterns::guardedPair, 1);
        Sync.thread_create(PublishedPatterns::guardedPair, 2);
    }

    static void serial(int unused) {
        int t = Sync.thread_create(PublishedPatterns::forward, 0);
        Sync.thread_join(t);
        Sync.thread_create(PublishedPatterns::reverse, 0);
    }

    // All workers have the *same* local order, but their stages can overlap.
    private static void threeStages(int unused) {
        ordered(1, 2);
        ordered(2, 3);
        ordered(3, 1);
    }

    private static void spawnStages(int n) {
        if (n > 0) {
            Sync.thread_create(PublishedPatterns::threeStages, 0);
            spawnStages(n - 1);
        }
    }

    static void phases(int n) {
        if (n == 2 || n == 3) spawnStages(n);
    }

    private static void branch(int n) {
        if (n == 0) reverse(0); else forward(0);
    }

    // BasicDeadlock.gee, with the starter's private monitor left explicit.
    static void adjacent(int n) {
        Sync.lock_require(3);
        Sync.thread_create(PublishedPatterns::branch, n);
        Sync.thread_create(PublishedPatterns::branch, n - 1);
        Sync.lock_release(3);
    }

    // JPF DiningPhil with the fixed six-seat setup statically unrolled.
    static void sixForks(int unused) {
        seat(0, 1);
        seat(1, 2);
        seat(2, 3);
        seat(3, 4);
        seat(4, 5);
        seat(5, 0);
    }

    private static void finish(int unused) {}
    private static void waitFor(int t) { Sync.thread_join(t); }

    static void twoWaiters(int unused) {
        int a = Sync.thread_create(PublishedPatterns::finish, 0);
        int b = Sync.thread_create(PublishedPatterns::waitFor, a);
        Sync.thread_join(a);
        Sync.thread_join(b);
    }

    static void joinTwice(int unused) {
        int worker = Sync.thread_create(PublishedPatterns::finish, 0);
        Sync.thread_join(worker);
        Sync.thread_join(worker);
    }

    // OpenJDK jcstress ResourceHierarchy. The third actor also uses ascending order.
    static void hierarchy(int unused) {
        seat(0, 1);
        seat(1, 2);
        seat(0, 2);
    }
}
