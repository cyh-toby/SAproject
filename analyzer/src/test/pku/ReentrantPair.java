import java.util.concurrent.locks.ReentrantLock;

public class ReentrantPair {
    private static void acquireBoth(ReentrantLock first, ReentrantLock second) {
        first.lock();
        try {
            second.lock();
            try {
                // Both locks are held here.
            } finally {
                second.unlock();
            }
        } finally {
            first.unlock();
        }
    }

    public static void main(String[] args) {
        ReentrantLock left = new ReentrantLock();
        ReentrantLock right = new ReentrantLock();
        new Thread(() -> acquireBoth(left, right)).start();
        new Thread(() -> acquireBoth(right, left)).start();
    }
}
