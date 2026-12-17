import java.util.concurrent.locks.ReentrantLock;

public class MixedOrdered {
    private static void access(ReentrantLock resource) {
        synchronized (resource) {
            resource.lock();
            try {
                // Both the object monitor and the explicit lock are held.
            } finally {
                resource.unlock();
            }
        }
    }

    public static void main(int x, int y) {
        ReentrantLock resource = new ReentrantLock();
        new Thread(() -> {
            if (x == -93) access(resource);
        }).start();
        if (x - y == -98) access(resource);
    }
}
