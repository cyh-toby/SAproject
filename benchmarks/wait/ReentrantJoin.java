public class ReentrantJoin {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object gate = new Object();
        Thread worker = new Thread(() -> {
            synchronized (gate) { gate.notify(); }
            synchronized (gate) {}
        });
        synchronized (gate) {
            synchronized (gate) {
                worker.start();
                gate.wait(0L);
            }
            if (mode == 61) worker.join(); // Still holds one level of gate.
        }
        worker.join();
    }
}
