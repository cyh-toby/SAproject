public class OverflowFiltered {
    public static void main(int sequence, int offset) throws InterruptedException {
        Object gate = new Object();
        Thread worker = new Thread(() -> {
            if (sequence < 0 && sequence - offset == Integer.MAX_VALUE - 2) {
                synchronized (gate) {}
            }
        });
        synchronized (gate) {
            worker.start();
            if (sequence + 1 == Integer.MIN_VALUE) worker.join();
        }
    }
}
