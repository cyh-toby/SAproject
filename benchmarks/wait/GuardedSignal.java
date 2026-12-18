public class GuardedSignal {
    private boolean ready;

    public static void main(String[] args) throws InterruptedException {
        int mode = Integer.parseInt(args[0]);
        GuardedSignal gate = new GuardedSignal();
        Thread signal = new Thread(() -> {
            synchronized (gate) {
                gate.ready = true;
                gate.notify();
            }
        });
        if (mode == 17) {
            signal.start();
            signal.join();
        }
        synchronized (gate) {
            if (mode != 17) signal.start();
            while (!gate.ready) gate.wait();
        }
        signal.join();
    }
}
