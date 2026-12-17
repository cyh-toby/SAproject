public class LabJoin {
    // B1 convention: a static method with the same name as the test class.
    public static void LabJoin(int x, int y, int z) throws InterruptedException {
        Object gate = new Object();
        Thread worker = new Thread(() -> {
            if (x - y == 9 && z == 5) synchronized (gate) {}
        });
        worker.start();
        if (x + y == z) {
            synchronized (gate) {
                worker.join();
            }
        }
    }
}
