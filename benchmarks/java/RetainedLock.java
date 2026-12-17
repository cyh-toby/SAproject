import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;

public class RetainedLock {
    private static void access(Lock lock) {
        lock.lock();
        try {
            // A nested acquisition returns before the caller starts the worker.
        } finally {
            lock.unlock();
        }
    }

    public static void main(int mask, int value) throws InterruptedException {
        Lock gate = new ReentrantLock();
        Thread worker = new Thread(() -> {
            if (value == 512) access(gate);
        });
        gate.lock();
        try {
            access(gate);
            worker.start();
            if ((mask ^ value) == -1) worker.join();
        } finally {
            gate.unlock();
        }
    }
}
