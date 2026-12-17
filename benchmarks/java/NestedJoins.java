public class NestedJoins {
    public static void main(String[] args) throws InterruptedException {
        final Object gate = new Object();
        Thread coordinator = new Thread() {
            @Override public void run() {
                Thread writer = new Thread() {
                    @Override public void run() {
                        synchronized (gate) {}
                    }
                };
                writer.start();
                try {
                    writer.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
        synchronized (gate) {
            coordinator.start();
            coordinator.join();
        }
    }
}
