package contexts;

public class RecursiveMonitor {
    static void visit(Object gate, int depth, Thread worker, int mode) throws InterruptedException {
        synchronized (gate) {
            if (depth > 0) visit(gate, depth - 1, worker, mode);
            if (depth == 2 && mode != 0) {
                worker.start();
                if (mode == 17) worker.join();
            }
        }
    }
    public static void main(int mode) throws InterruptedException {
        Object gate = new Object();
        Thread worker = new Thread(() -> { synchronized (gate) {} });
        visit(gate, 2, worker, mode);
        if (mode != 0 && mode != 17) worker.join();
    }
}
