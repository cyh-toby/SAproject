public class CounterReentry {
    private synchronized int snapshot() {
        return 0;
    }

    public static void main(String[] args) throws InterruptedException {
        final CounterReentry counter = new CounterReentry();
        Thread reporter = new Thread() {
            @Override public void run() {
                counter.snapshot();
            }
        };
        synchronized (counter) {
            counter.snapshot();
            // Returning from snapshot only releases the inner acquisition.
            reporter.start();
            reporter.join();
        }
    }
}
