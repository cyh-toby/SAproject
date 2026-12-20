public class TwinWake {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object gate = new Object();
        Thread second = new Thread(() -> {
            synchronized (gate) {
                new Thread(() -> {
                    synchronized (gate) {
                        gate.notify();
                        if (mode != 12) gate.notify();
                    }
                }).start();
                try { gate.wait(); } catch (InterruptedException ignored) {}
            }
        });
        synchronized (gate) {
            second.start();
            gate.wait();
        }
    }
}
