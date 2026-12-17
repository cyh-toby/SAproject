public class CounterRelease {
    private synchronized int snapshot() {
        return 0;
    }

    public static void main(String[] args) throws InterruptedException {
        final CounterRelease counter = new CounterRelease();
        Thread reporter = new Thread() {
            @Override public void run() {
                counter.snapshot();
            }
        };
        synchronized (counter) {
            counter.snapshot();
            reporter.start();
        }
        reporter.join();
    }
}
