public class BroadcastRing {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object outer = new Object();
        Object gate = new Object();
        Thread second = new Thread(() -> {
            synchronized (gate) {
                new Thread(() -> {
                    synchronized (gate) {
                        gate.notifyAll();
                        if (mode == 89) synchronized (outer) {}
                    }
                }).start();
                try { gate.wait(); } catch (InterruptedException ignored) {}
            }
        });
        synchronized (outer) {
            synchronized (gate) {
                second.start();
                gate.wait();
            }
        }
    }
}
