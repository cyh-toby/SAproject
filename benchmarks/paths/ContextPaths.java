// Standalone Java methods. Analyze a single entry by its full static signature.
public class ContextPaths {
    private volatile int flag;

    private static void pair(Object first, Object second) {
        synchronized (first) {
            synchronized (second) {}
        }
    }

    // An optional decoy and a reversal of start order change both worker ids.
    public static void reorder(int x, int y) {
        Object a = new Object(), b = new Object();
        Thread left = new Thread(() -> { if (x == 11) pair(a, b); });
        Thread right = new Thread(() -> { if (y == -13) pair(b, a); });
        if (y < 0) new Thread(() -> {}).start();
        if (x > 0) {
            right.start();
            left.start();
        } else {
            left.start();
            right.start();
        }
    }

    // Only the real worker, never the decoy, needs the monitor held across join.
    public static void joinTarget(int x, int y) throws InterruptedException {
        Object a = new Object();
        Thread decoy = new Thread(() -> {});
        Thread worker = new Thread(() -> { if (y == 6) synchronized (a) {} });
        if (x == 4) decoy.start();
        synchronized (a) {
            worker.start();
            if (x == 4) worker.join();
            else decoy.join();
        }
    }

    // A conditional sibling changes the grandchild's index. Its closure includes
    // an object selected by the parent and an integer computed by the parent.
    public static void nested(int x, int y) {
        Object a = new Object(), b = new Object();
        new Thread(() -> {
            Object first = x == 7 ? a : new Object();
            int key = y + 1;
            if (x > 0) new Thread(() -> {}).start();
            new Thread(() -> { if (key == 20) pair(first, b); }).start();
        }).start();
        new Thread(() -> { if (y > 0) pair(b, a); }).start();
    }

    // The two calls below execute one allocation instruction in different threads.
    private static Object fresh() { return new Object(); }

    private static void local(int x, boolean reverse, Object a) {
        Object own = fresh();
        if (x != 0) {
            if (reverse) pair(a, own);
            else pair(own, a);
        }
    }

    public static void privateLocks(int x, int y) {
        Object a = new Object();
        new Thread(() -> local(x, false, a)).start();
        new Thread(() -> local(y, true, a)).start();
    }

    // Class objects and string literals keep the same identity across first uses.
    public static void interned(int x, int y) {
        new Thread(() -> { if (x == 5) pair(ContextPaths.class, "gate"); }).start();
        new Thread(() -> { if (y == 9) pair("gate", ContextPaths.class); }).start();
    }

    // On the same object, the explicit lock and intrinsic monitor differ.
    public static void explicit(int x, int y) {
        if (x > 0) new Thread(() -> {}).start();
        var lock = new java.util.concurrent.locks.ReentrantLock();
        new Thread(() -> {
            if (x == 4) synchronized (lock) {
                lock.lock();
                lock.unlock();
            }
        }).start();
        new Thread(() -> {
            if (y == 7) {
                lock.lock();
                synchronized (lock) {}
                lock.unlock();
            }
        }).start();
    }

    // Both allocations and both launches reuse one site in two loop iterations.
    public static void loopSites(int x, int y) {
        Object[] locks = new Object[2];
        for (int i = 0; i < 2; i++) locks[i] = fresh();
        for (int i = 0; i < 2; i++) {
            int slot = i;
            new Thread(() -> {
                if (slot == 0 ? x == 2 : y == 3) pair(locks[slot], locks[1 - slot]);
            }).start();
        }
    }

    // The read and write guards are contradictory even when y enables both workers.
    public static void disjointGuards(int x, int y) {
        ContextPaths box = new ContextPaths();
        Object a = new Object(), b = new Object();
        new Thread(() -> {
            if (x > 0) box.flag = 1;
            if (y == 7) pair(b, a);
        }).start();
        new Thread(() -> {
            if (x <= 0 && y == 7 && box.flag == 1) pair(a, b);
        }).start();
    }

    // The provisional value is zero. With x=8 and y=7 the writer may publish
    // one before either thread locks anything, so the first read is uncertain.
    public static void interfering(int x, int y) {
        ContextPaths box = new ContextPaths();
        Object a = new Object(), b = new Object();
        new Thread(() -> {
            if (x == 8) box.flag = 1;
            pair(b, a);
        }).start();
        new Thread(() -> {
            if (y == 7 && box.flag == 1) pair(a, b);
        }).start();
    }

    // Swapping the order of the write and the lock pair changes the answer:
    // the two first acquisitions may block the only store which would alter the read.
    public static void beforeStore(int x, int y) {
        ContextPaths box = new ContextPaths();
        Object a = new Object(), b = new Object();
        new Thread(() -> {
            if (x == 8) synchronized (a) {
                synchronized (b) { box.flag = 1; }
            }
        }).start();
        new Thread(() -> {
            if (y == 7) synchronized (b) {
                if (box.flag == 0) synchronized (a) {}
            }
        }).start();
    }

    // The monitor protects the array accesses. An index collision is feasible
    // exactly when both numbers are positive and have the same low bit.
    public static void arrayAlias(int x, int y) {
        int[] cells = new int[2];
        Object a = new Object();
        new Thread(() -> {
            if (x > 0) synchronized (cells) { cells[x & 1] = 1; }
        }).start();
        new Thread(() -> {
            if (y > 0) synchronized (cells) {
                if (cells[y & 1] == 1) synchronized (a) {}
            }
        }).start();
    }

    // Publications after the join cannot affect the terminated reader.
    public static void afterReader(int x, int y) throws InterruptedException {
        ContextPaths box = new ContextPaths();
        Object a = new Object();
        Thread reader = new Thread(() -> {
            if (y == 7 && box.flag == 1) synchronized (a) {}
        });
        synchronized (a) {
            reader.start();
            reader.join();
            if (x == 8) box.flag = 1;
        }
    }
}
