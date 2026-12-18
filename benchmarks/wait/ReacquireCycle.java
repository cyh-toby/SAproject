public class ReacquireCycle {
    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        Object outer = new Object(), gate = new Object();
        Thread signal = new Thread(() -> {
            synchronized (gate) {
                gate.notify();
                if (mode == -7) synchronized (outer) {}
            }
        });
        synchronized (outer) {
            synchronized (gate) {
                signal.start();
                gate.wait();
            }
        }
        signal.join();
    }
}
