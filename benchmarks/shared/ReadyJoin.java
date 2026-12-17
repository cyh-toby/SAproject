public class ReadyJoin {
    private static volatile boolean ready;

    public static void main(String[] args) throws InterruptedException {
        int x = Integer.parseInt(args[0]);
        int y = Integer.parseInt(args[1]);
        Object gate = new Object();
        Thread worker = new Thread(() -> {
            if (ready && y == 18) {
                synchronized (gate) {}
            }
        });
        synchronized (gate) {
            worker.start();
            ready = x == 17;
            worker.join();
        }
    }
}
