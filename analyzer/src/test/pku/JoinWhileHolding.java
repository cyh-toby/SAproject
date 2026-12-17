public class JoinWhileHolding {
    public static void main(String[] args) throws InterruptedException {
        Object gate = new Object();
        Thread worker = new Thread() {
            @Override
            public void run() {
                synchronized (gate) {}
            }
        };

        synchronized (gate) {
            worker.start();
            worker.join();
        }
    }
}
