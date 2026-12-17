import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

public class SeparateMonitor {
    private static void access(Lock lock) {
        lock.lock();
        try {
            // This critical section only uses the explicit lock.
        } finally {
            lock.unlock();
        }
    }

    public static void main(int mask, int value) throws InterruptedException {
        Lock gate = new ReentrantLock();
        Thread worker = new Thread(() -> {
            if (value == 512) access(gate);
        });
        synchronized (gate) {
            access(gate);
            worker.start();
            if ((mask ^ value) == -1) worker.join();
        }
    }
}
