public class ArrayOverwrite {
    private static final int[] states = new int[2];

    public static void main(int state) throws InterruptedException {
        Object gate = new Object(), guard = new Object();
        Thread worker = new Thread(() -> {
            synchronized (guard) {
                if (states[1] == 42) {
                    synchronized (gate) {}
                }
            }
        });
        synchronized (gate) {
            synchronized (guard) {
                worker.start();
                states[1] = state;
                // The worker can only acquire guard after this overwrite.
                states[1] = 0;
            }
            worker.join();
        }
    }
}
