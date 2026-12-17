package contexts;

import java.util.concurrent.locks.ReentrantLock;

public class RecursiveLock {
    static void visit(ReentrantLock gate, int depth, Thread worker, int mode) throws InterruptedException {
        gate.lock();
        try {
            if (depth > 0) visit(gate, depth - 1, worker, mode);
            if (depth == 2 && mode != 0) {
                worker.start();
                if (mode == 17) worker.join();
            }
        } finally {
            gate.unlock();
        }
    }
    public static void main(int mode) throws InterruptedException {
        ReentrantLock gate = new ReentrantLock();
        Thread worker = new Thread(() -> { gate.lock(); gate.unlock(); });
        visit(gate, 2, worker, mode);
        if (mode != 0 && mode != 17) worker.join();
    }
}
