import java.util.concurrent.locks.ReentrantLock;

public class MixedInversion {
    public static void main(int x, int y) {
        ReentrantLock resource = new ReentrantLock();
        new Thread(() -> {
            if (x == -93) {
                synchronized (resource) {
                    resource.lock();
                    try {
                        // Both the object monitor and the explicit lock are held.
                    } finally {
                        resource.unlock();
                    }
                }
            }
        }).start();
        if (x - y == -98) {
            resource.lock();
            try {
                synchronized (resource) {}
            } finally {
                resource.unlock();
            }
        }
    }
}
