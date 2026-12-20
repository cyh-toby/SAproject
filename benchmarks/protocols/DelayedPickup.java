public class DelayedPickup {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object first = new Object();
        Object second = new Object();
        Thread sender = new Thread(() -> {
            synchronized (first) {
                first.notify();
                synchronized (second) {
                    if (mode != 67) {
                        new Thread(() -> {
                            synchronized (second) { second.notify(); }
                        }).start();
                    }
                    try { second.wait(); } catch (InterruptedException ignored) {}
                }
            }
        });
        synchronized (first) {
            sender.start();
            first.wait();
        }
    }
}
