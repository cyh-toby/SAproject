public class BroadcastDebt {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object gate = new Object();
        Thread first = new Thread(() -> {
            synchronized (gate) {
                gate.notifyAll();
                if (mode == 23) gate.notifyAll();
            }
        });
        Thread second = new Thread(() -> {
            synchronized (gate) { gate.notifyAll(); }
        });
        synchronized (gate) {
            first.start();
            gate.wait();
            if (mode != 23) second.start();
            gate.wait();
        }
    }
}
