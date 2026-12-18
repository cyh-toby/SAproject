public class LostSignal {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object gate = new Object();
        Thread signal = new Thread(() -> {
            synchronized (gate) { gate.notify(); }
        });
        if (mode == 17) {
            signal.start();
            signal.join(); // The wait set was empty at notification time.
        }
        synchronized (gate) {
            if (mode != 17) signal.start();
            gate.wait();
        }
        signal.join();
    }
}
