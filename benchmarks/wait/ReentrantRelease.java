public class ReentrantRelease {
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
                if (mode == 61) gate.wait(0L);
                else gate.wait();
            }
        }
        worker.join();
    }
}
