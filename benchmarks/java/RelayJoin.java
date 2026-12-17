public class RelayJoin {
    private static Thread after(final Thread predecessor) {
        return new Thread() {
            @Override public void run() {
                try {
                    predecessor.join();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        };
    }

    public static void main(String[] args) throws InterruptedException {
        final Object file = new Object();
        Thread writer = new Thread() {
            @Override public void run() {
                synchronized (file) {}
            }
        };
        Thread indexer = after(writer);
        Thread publisher = after(indexer);
        synchronized (file) {
            writer.start();
            indexer.start();
            publisher.start();
            publisher.join();
        }
    }
}
