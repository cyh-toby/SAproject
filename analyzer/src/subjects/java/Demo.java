// Legacy J1 example. Compile this input for analysis, never invoke the native methods.
class Sync {
    interface Target { void run(int x); }
    static native void lock_require(int lockId);
    static native void lock_release(int lockId);
    static native int thread_create(Target entry, int arg);
    static native void thread_join(int tid);
}

public class Demo {
    static void worker(int x) {
        if (x > 0) {
            Sync.lock_require(1);
            Sync.lock_release(1);
        }
    }

    public static void main(int x) {
        Sync.lock_require(1);
        int child = Sync.thread_create(Demo::worker, x);
        Sync.thread_join(child);
        Sync.lock_release(1);
    }
}
