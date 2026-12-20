import java.util.Arrays;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** Call the original TwinWake.main in a fresh daemon group and sample its terminal frontier. */
public final class TwinWakeAudit {
    private static Thread[] live(ThreadGroup group) {
        Thread[] threads = new Thread[8]; // at most three including the launcher
        int count = group.enumerate(threads, false);
        if (count >= threads.length) throw new AssertionError("unexpected thread count");
        return Arrays.stream(threads, 0, count).filter(Thread::isAlive).toArray(Thread[]::new);
    }

    private static int check(int mode) throws InterruptedException {
        var error = new AtomicReference<Throwable>();
        ThreadGroup group = new ThreadGroup("TwinWake-" + mode) {
            @Override public void uncaughtException(Thread t, Throwable e) {
                error.compareAndSet(null, e);
            }
        };
        Thread main = new Thread(group, () -> {
            try { TwinWake.main(new String[] {Integer.toString(mode)}); }
            catch (InterruptedException e) { /* observer cleanup after sampling */ }
        }, "caller");
        main.setDaemon(true);
        main.start();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        try {
            while (System.nanoTime() < until) {
                if (error.get() != null) throw new AssertionError(error.get());
                Thread[] now = live(group);
                if (now.length == 0) {
                    if (mode != 13 || error.get() != null) throw new AssertionError("unexpected return");
                    return 0;
                }
                if (mode == 12 && now.length == 1 && now[0].getState() == Thread.State.WAITING) {
                    // The sender has terminated. Check the same thread is still waiting in the sample.
                    Thread t = now[0];
                    Thread.sleep(2);
                    Thread[] again = live(group);
                    if (again.length == 1 && again[0] == t && t.getState() == Thread.State.WAITING
                            && Arrays.stream(t.getStackTrace()).anyMatch(s -> s.getClassName().equals("TwinWake"))) {
                        if (error.get() != null) throw new AssertionError(error.get());
                        return t == main ? 1 : 2;
                    }
                }
                LockSupport.parkNanos(TimeUnit.MICROSECONDS.toNanos(100));
            }
            throw new AssertionError("mode " + mode + " failed to reach the expected frontier");
        } finally {
            // No interruption occurs before the result is sampled.
            Thread[] rest = live(group);
            for (Thread t : rest) t.interrupt();
            for (Thread t : rest) t.join(1000);
            if (live(group).length != 0) throw new AssertionError("unreaped daemon");
        }
    }

    public static void main(String[] args) throws Exception {
        int rounds = Integer.parseInt(args[0]);
        int[] counts = new int[3];
        for (int i = 0; i < rounds; i++) {
            counts[check(12)]++;
            counts[check(13)]++;
        }
        System.out.println("Java " + Runtime.version());
        System.out.printf("input=12 one waiter %d/%d (main=%d, second=%d)%n",
                counts[1]+counts[2], rounds, counts[1], counts[2]);
        System.out.printf("input=13 all threads finished %d/%d%n", counts[0], rounds);
    }
}
