import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Run with JDK 17: java examples/PoolProbe.java
 * A controlled schedule for an illustrative two-parent workload.
 * No network, test framework or application dependencies.
 */
public class PoolProbe {
    private static final int PARENTS = 2;

    private static void run(int maximum, int queueCapacity, boolean expectStall)
            throws Exception {
        var executor = new ThreadPoolExecutor(PARENTS, maximum, 0L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                new ThreadPoolExecutor.CallerRunsPolicy());
        // Force both parents to start before the first child submission.
        var bothRunning = new CyclicBarrier(PARENTS);
        var bothSubmitted = new CountDownLatch(PARENTS);
        var workers = new ConcurrentLinkedQueue<Thread>();
        var completed = new AtomicInteger();
        var inline = new AtomicInteger();
        List<Future<Integer>> parents = new ArrayList<>();
        try {
            for (int i = 0; i < PARENTS; i++) {
                parents.add(executor.submit(() -> {
                    var parent = Thread.currentThread();
                    workers.add(parent);
                    bothRunning.await(5, TimeUnit.SECONDS);
                    var child = executor.submit(() -> {
                        if (Thread.currentThread() == parent) inline.incrementAndGet();
                        completed.incrementAndGet();
                        return 1;
                    });
                    bothSubmitted.countDown();
                    return child.get();
                }));
            }
            if (!bothSubmitted.await(6, TimeUnit.SECONDS))
                throw new AssertionError("Inconclusive: setup did not finish");
            if (expectStall) {
                // Both tasks are known to wait only for their own queued children.
                // The deadline merely bounds observation. A timeout is never the oracle.
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (!workers.stream().allMatch(PoolProbe::waitingForChild)
                        && System.nanoTime() < deadline) Thread.sleep(5);
                if (!workers.stream().allMatch(PoolProbe::waitingForChild)
                        || executor.getQueue().size() != PARENTS
                        || executor.getPoolSize() != PARENTS || completed.get() != 0)
                    throw new AssertionError("Inconclusive: closed wait state not observed");
            } else {
                for (var parent : parents) {
                    if (parent.get(5, TimeUnit.SECONDS) != 1) throw new AssertionError();
                }
                if (completed.get() != PARENTS || !executor.getQueue().isEmpty())
                    throw new AssertionError("Expected all children to finish");
            }
            var bean = ManagementFactory.getThreadMXBean();
            long[] locks = bean.isSynchronizerUsageSupported()
                    ? bean.findDeadlockedThreads() : bean.findMonitorDeadlockedThreads();
            System.out.printf("core=2 max=%d queueCapacity=%d peak=%d queued=%d " +
                            "childrenDone=%d callerRuns=%d JVMlockCycle=%s result=%s%n",
                    maximum, queueCapacity, executor.getLargestPoolSize(),
                    executor.getQueue().size(), completed.get(), inline.get(), locks != null,
                    expectStall ? "CLOSED_WAIT" : "FINISHED");
        } finally {
            executor.shutdownNow(); // Interrupt the observed wait and release all workers.
            if (!executor.awaitTermination(5, TimeUnit.SECONDS))
                throw new AssertionError("Worker cleanup failed");
        }
    }

    private static boolean waitingForChild(Thread t) {
        if (t.getState() != Thread.State.WAITING) return false;
        for (var frame : t.getStackTrace())
            if (frame.getClassName().equals("java.util.concurrent.FutureTask")
                    && frame.getMethodName().equals("get")) return true;
        return false;
    }

    public static void main(String[] args) throws Exception {
        run(4, 2, true);
        run(4, 1, false);
        run(2, 1, false);
        run(2, 2, true);
    }
}
